// SPDX-License-Identifier: Apache-2.0
//
// Alert sound, desktop notifications and the kiosk sound on the real stack (JENNIFER P0 (3),
// ADR-0011 C-313, C-314; docs/15 §3.2, §3.4, §9.9a; docs/18 A.28 T-E2E-alert-sound-1~5 and
// T-SEC-129). The page gets a recording AudioContext and Notification before any script runs
// (context.addInitScript), so the tests judge the recorded calls, never real sound. Every alert is
// a real transition of the alert engine: an own rule on the seed alert's application with a
// critical condition that any traffic meets (createOwnRule), pushed over the stack's real /ws.
//   1  the account card saves the settings through PUT /auth/me/preferences (= GET afterwards); the
//      permission is asked from the button click only
//   2  a new critical firing: the critical tones, the desktop notification (tag = the FIRING event,
//      title and body as text, requireInteraction) and the assertive line
//   3  two tabs of one browser: one tab sounds and notifies
//   4  the kiosk with alert_sound=on repeats the unacknowledged critical alert every repeat_s and
//      stops after the ACK; the badge counts it
//   5  (with T-SEC-129) no request leaves the stack, no service worker, no alert content in browser
//      storage, a hostile rule name stays text, a user who may not see the application hears and
//      sees nothing
import { randomBytes } from 'node:crypto';

import type { BrowserContext, Page } from '@playwright/test';

import { expect, storageStateOf, test } from '../fixtures/stack';
import { XSS_PAYLOADS } from '../fixtures/xssPayloads';
import {
  createOwnRule,
  deleteRuleQuietly,
  runTag,
  waitForRuleEvent,
} from '../required/alertsChecks';
import { ApiSession } from '../stack/api';
import { manifestAlert } from '../stack/manifest';

test.use({ wsMode: 'server', role: 'operator' });

const SOUND = { type: 'req', description: 'C-313' };
const KIOSK = { type: 'req', description: 'C-314' };
const SEC = { type: 'req', description: 'SEC-129' };

/** Fires at once on any traffic of the seed application, as critical. */
const CRITICAL_NOW = { condition: { operator: '>=', critical: 0 } } as const;

/** What the fakes of the page recorded (window.__argosSound). */
interface Recorded {
  readonly tones: { readonly hz: number | null; readonly at: number }[];
  readonly notifications: {
    readonly title: string;
    readonly body: string;
    readonly tag: string;
    readonly requireInteraction: boolean;
  }[];
  readonly requests: number;
}

/**
 * The recording fakes (in the page, before the application): an AudioContext whose oscillators note
 * their first frequency and start time, a Notification that notes what it shows; the permission
 * starts as `initialPermission`.
 */
async function installFakes(
  context: BrowserContext,
  initialPermission: NotificationPermission,
): Promise<void> {
  await context.addInitScript((permission: string) => {
    const record = { tones: [], notifications: [], requests: 0 } as {
      tones: { hz: number | null; at: number }[];
      notifications: unknown[];
      requests: number;
    };
    (window as unknown as { __argosSound: unknown }).__argosSound = record;
    const param = () => ({
      setValueAtTime: () => undefined,
      linearRampToValueAtTime: () => undefined,
      exponentialRampToValueAtTime: () => undefined,
    });
    class RecordingAudioContext {
      state = 'running';
      currentTime = 0;
      destination = {};
      createOscillator() {
        const tone: { hz: number | null; at: number } = { hz: null, at: Date.now() };
        record.tones.push(tone);
        return {
          type: '',
          frequency: {
            ...param(),
            setValueAtTime: (value: number) => {
              tone.hz ??= value;
            },
          },
          connect: () => undefined,
          start: () => undefined,
          stop: () => undefined,
        };
      }
      createGain() {
        return { gain: param(), connect: () => undefined };
      }
      resume() {
        this.state = 'running';
        return Promise.resolve();
      }
      addEventListener() {
        return undefined;
      }
    }
    class RecordingNotification {
      static permission = permission;
      static requestPermission() {
        record.requests += 1;
        RecordingNotification.permission = 'granted';
        return Promise.resolve('granted');
      }
      onclick: unknown = null;
      constructor(title: string, options?: NotificationOptions) {
        record.notifications.push({
          title,
          body: options?.body ?? '',
          tag: options?.tag ?? '',
          requireInteraction: options?.requireInteraction ?? false,
        });
      }
      close() {
        return undefined;
      }
    }
    Object.defineProperty(window, 'AudioContext', { value: RecordingAudioContext });
    Object.defineProperty(window, 'Notification', { value: RecordingNotification });
  }, initialPermission);
}

async function recorded(page: Page): Promise<Recorded> {
  return page.evaluate(() => (window as unknown as { __argosSound: Recorded }).__argosSound);
}

/** The critical sequences (960 Hz starting a run of 960/720 tones) recorded since `since`. */
function criticalSequences(rec: Recorded, since: number): number {
  const tones = rec.tones.filter((t) => t.at >= since);
  let sequences = 0;
  let previous: number | null = null;
  for (const tone of tones) {
    if (tone.hz === 960 && previous !== 720 && previous !== 960) {
      sequences += 1;
    }
    previous = tone.hz;
  }
  return sequences;
}

async function setPreferences(api: ApiSession, body: unknown): Promise<void> {
  await api.request('PUT', '/auth/me/preferences', { body, expect: [200] });
}

const SOUND_ON = {
  alert_sound: {
    enabled: true,
    min_severity: 'critical',
    repeat_s: 0,
    volume: 70,
    resolved_chime: false,
  },
  desktop_notify: { enabled: true, min_severity: 'critical' },
  alert_scope: 'all_visible',
} as const;

const SOUND_OFF = {
  alert_sound: { enabled: false, repeat_s: 60 },
  desktop_notify: { enabled: false },
  alert_scope: 'all_visible',
} as const;

/** Requests of the context to anything but the stack origin. */
function watchExternal(context: BrowserContext, origin: string): string[] {
  const external: string[] = [];
  context.on('request', (request) => {
    const url = request.url();
    if (!url.startsWith(origin) && !url.startsWith('data:') && !url.startsWith('blob:')) {
      external.push(url);
    }
  });
  return external;
}

/** Storage keys and values of the page (localStorage and sessionStorage). */
async function storageOf(page: Page): Promise<Record<string, string>> {
  return page.evaluate(() => {
    const out: Record<string, string> = {};
    for (const storage of [localStorage, sessionStorage]) {
      for (let i = 0; i < storage.length; i += 1) {
        const key = storage.key(i);
        if (key !== null) {
          out[key] = storage.getItem(key) ?? '';
        }
      }
    }
    return out;
  });
}

test.describe('alert sound and desktop notifications (C-313)', () => {
  test.describe.configure({ mode: 'serial' });

  test.afterEach(async ({ apiAs }) => {
    const api = await apiAs('operator');
    await setPreferences(api, SOUND_OFF);
  });

  test(
    'T-E2E-alert-sound-1 the account card saves the settings (= GET /auth/me/preferences); the permission is asked by the click only',
    { annotation: [SOUND, SEC] },
    async ({ page, apiAs }) => {
      await installFakes(page.context(), 'default');
      const api = await apiAs('operator');
      await setPreferences(api, SOUND_OFF);
      await page.goto('/account');
      const card = page.getByTestId('alert-sound-settings');
      await expect(card).toBeVisible();
      expect((await recorded(page)).requests).toBe(0);
      await page.getByTestId('alert-sound-enabled').click();
      await page.getByTestId('alert-sound-repeat-30').click();
      await page.getByTestId('alert-scope-mine').click();
      await page.getByTestId('alert-desktop-allow').click();
      await expect(page.getByTestId('alert-desktop-permission')).toHaveAttribute(
        'data-permission',
        'granted',
      );
      expect((await recorded(page)).requests).toBe(1);
      const saved = page.waitForResponse(
        (r) => r.url().endsWith('/api/v1/auth/me/preferences') && r.request().method() === 'PUT',
      );
      await page.getByTestId('alert-sound-save').click();
      expect((await saved).status()).toBe(200);
      await expect(page.getByTestId('alert-sound-saved')).toBeVisible();
      const stored = await api.data<{
        alert_sound: { enabled: boolean; repeat_s: number };
        alert_scope: string;
        updated_at: string | null;
      }>('/auth/me/preferences');
      expect(stored.alert_sound).toMatchObject({ enabled: true, repeat_s: 30 });
      expect(stored.alert_scope).toBe('my_teams');
      expect(stored.updated_at).not.toBeNull();
      // The top bar's speaker button appears with the sound on.
      await page.reload();
      await expect(page.getByTestId('alert-sound-toggle')).toBeVisible();
    },
  );

  test(
    'T-E2E-alert-sound-2 a new critical firing sounds, shows a desktop notification and the assertive line (T-SEC-129a: no outside request, no service worker)',
    { annotation: [SOUND, SEC] },
    async ({ page, seed, apiAs, ws, session }) => {
      test.setTimeout(240_000);
      const external = watchExternal(page.context(), session.stack_url);
      await installFakes(page.context(), 'granted');
      const alert = manifestAlert(seed);
      const api = await apiAs('operator');
      await setPreferences(api, SOUND_ON);
      await page.goto('/overview');
      await ws.waitForSubscription('alert', 20_000);
      const since = Date.now();
      const name = `E2E sound ${runTag()}`;
      const ruleId = await createOwnRule(api, alert, name, CRITICAL_NOW);
      try {
        const firing = await waitForRuleEvent(api, alert.app_id, ruleId, 'FIRING', 150_000);
        await expect
          .poll(async () => (await recorded(page)).notifications.map((n) => n.tag), {
            timeout: 20_000,
          })
          .toContain(firing.event_id);
        const rec = await recorded(page);
        const shown = rec.notifications.find((n) => n.tag === firing.event_id);
        expect(shown?.title).toMatch(/^Critical · /);
        expect(shown?.body.startsWith(name)).toBe(true);
        expect(shown?.requireInteraction).toBe(true);
        expect(shown?.body.length).toBeLessThanOrEqual(200);
        expect(criticalSequences(rec, since)).toBeGreaterThanOrEqual(1);
        await expect(page.getByTestId('alert-sound-live')).toContainText('Critical alert:');
        const workers = await page.evaluate(async () =>
          'serviceWorker' in navigator
            ? (await navigator.serviceWorker.getRegistrations()).length
            : 0,
        );
        expect(workers, 'no service worker').toBe(0);
        expect(external, 'requests outside the stack').toEqual([]);
        // Browser storage holds no alert content (16 §8.9): no rule, app or event text.
        const storage = await storageOf(page);
        for (const [key, value] of Object.entries(storage)) {
          expect(key.startsWith('argos.ui.'), key).toBe(true);
          expect(value, key).not.toContain(name);
          expect(value, key).not.toContain(alert.rule_name);
        }
      } finally {
        await deleteRuleQuietly(api, ruleId);
      }
    },
  );

  test(
    'T-E2E-alert-sound-3 two tabs of one browser: one sounds and notifies',
    { annotation: [SOUND] },
    async ({ page, seed, apiAs, ws }) => {
      test.setTimeout(240_000);
      await installFakes(page.context(), 'granted');
      const alert = manifestAlert(seed);
      const api = await apiAs('operator');
      await setPreferences(api, SOUND_ON);
      await page.goto('/overview');
      await ws.waitForSubscription('alert', 20_000);
      const second = await page.context().newPage();
      await second.goto('/overview');
      await expect(second.getByTestId('app-shell')).toBeVisible();
      // Both tabs subscribed (the second one through its own socket).
      await second.waitForTimeout(2_000);
      const since = Date.now();
      const ruleId = await createOwnRule(api, alert, `E2E tabs ${runTag()}`, CRITICAL_NOW);
      try {
        const firing = await waitForRuleEvent(api, alert.app_id, ruleId, 'FIRING', 150_000);
        const tagged = async (): Promise<number> => {
          const a = (await recorded(page)).notifications.filter((n) => n.tag === firing.event_id);
          const b = (await recorded(second)).notifications.filter((n) => n.tag === firing.event_id);
          return a.length + b.length;
        };
        await expect.poll(tagged, { timeout: 20_000 }).toBe(1);
        // Give a second tab time to answer too, then count again.
        await page.waitForTimeout(3_000);
        expect(await tagged()).toBe(1);
        const sequences =
          criticalSequences(await recorded(page), since) +
          criticalSequences(await recorded(second), since);
        expect(sequences, 'critical sounds of both tabs together').toBe(1);
      } finally {
        await second.close();
        await deleteRuleQuietly(api, ruleId);
      }
    },
  );

  test(
    'T-E2E-alert-sound-4 the kiosk with alert_sound=on repeats the unacknowledged critical alert and stops after the ACK',
    { annotation: [KIOSK] },
    async ({ page, seed, apiAs }) => {
      test.setTimeout(300_000);
      await installFakes(page.context(), 'denied');
      const alert = manifestAlert(seed);
      const api = await apiAs('operator');
      // The user's sound is off; the kiosk URL turns it on for that screen.
      await setPreferences(api, {
        ...SOUND_OFF,
        alert_sound: { enabled: false, repeat_s: 30, min_severity: 'critical' },
      });
      const ruleId = await createOwnRule(api, alert, `E2E kiosk ${runTag()}`, CRITICAL_NOW);
      try {
        const firing = await waitForRuleEvent(api, alert.app_id, ruleId, 'FIRING', 150_000);
        await page.goto('/overview?kiosk=1&alert_sound=on');
        const badge = page.getByTestId('kiosk-sound');
        await expect(badge).toHaveAttribute('data-state', 'on');
        await expect
          .poll(
            async () =>
              Number(await page.getByTestId('kiosk-sound-count').getAttribute('data-count')),
            { timeout: 40_000 },
          )
          .toBeGreaterThanOrEqual(1);
        const since = Date.now();
        await expect
          .poll(async () => criticalSequences(await recorded(page), since), { timeout: 45_000 })
          .toBeGreaterThanOrEqual(1);

        await api.request('POST', `/alerts/events/${encodeURIComponent(firing.event_id)}/ack`, {
          body: { note: 'E2E alert sound' },
          expect: [200],
        });
        // The ACKED push refreshes the count; nothing else of the stack fires critical.
        await expect(page.getByTestId('kiosk-sound-count')).toHaveAttribute('data-count', '0', {
          timeout: 40_000,
        });
        const afterAck = Date.now() + 1_000;
        await page.waitForTimeout(35_000);
        expect(criticalSequences(await recorded(page), afterAck), 'no repeat after the ACK').toBe(
          0,
        );
      } finally {
        await deleteRuleQuietly(api, ruleId);
      }
    },
  );

  test(
    'T-E2E-alert-sound-5 T-SEC-129b a hostile rule name stays text in the notification and the assertive line; T-SEC-129c a user who may not see the application gets nothing',
    { annotation: [SOUND, SEC] },
    async ({ page, seed, apiAs, ws, browser, session }) => {
      test.setTimeout(300_000);
      await installFakes(page.context(), 'granted');
      const alert = manifestAlert(seed);
      const api = await apiAs('operator');
      await setPreferences(api, SOUND_ON);

      // A viewer that may see no application (listed scope without grants), sound and desktop on.
      const admin = await apiAs('admin');
      const username = `e2e-sound-${randomBytes(3).toString('hex')}`;
      const password = `E2e-${randomBytes(12).toString('base64url')}`;
      const created = await admin.request<{ data: { user: { id: string } } }>(
        'POST',
        '/admin/users',
        {
          body: {
            username,
            roles: ['viewer'],
            password,
            must_change_password: false,
            app_access: { scope: 'listed', apps: [], groups: [] },
          },
          expect: [200, 201],
        },
      );
      const userId = created.body?.data.user.id ?? '';
      const outsider = new ApiSession(session.stack_url);
      await outsider.login(username, password);
      await setPreferences(outsider, SOUND_ON);
      const outsiderContext = await browser.newContext({
        baseURL: session.stack_url,
        storageState: storageStateOf(outsider),
      });
      await installFakes(outsiderContext, 'granted');
      const outsiderPage = await outsiderContext.newPage();

      const payload = XSS_PAYLOADS[0] ?? '<img src=x onerror=window.__xss=1>';
      const name = `${payload} ${runTag()}`;
      await page.goto('/overview');
      await ws.waitForSubscription('alert', 20_000);
      await outsiderPage.goto('/overview');
      await expect(outsiderPage.getByTestId('app-shell')).toBeVisible();
      const since = Date.now();
      const ruleId = await createOwnRule(api, alert, name, CRITICAL_NOW);
      try {
        const firing = await waitForRuleEvent(api, alert.app_id, ruleId, 'FIRING', 150_000);
        await expect
          .poll(async () => (await recorded(page)).notifications.map((n) => n.tag), {
            timeout: 20_000,
          })
          .toContain(firing.event_id);
        const shown = (await recorded(page)).notifications.find((n) => n.tag === firing.event_id);
        // Text only: the payload as written (one line, at most 200 characters).
        expect(shown?.body.startsWith(payload.replace(/\s+/g, ' ').trim())).toBe(true);
        await expect(page.getByTestId('alert-sound-live')).toContainText(payload);
        expect(
          await page.evaluate(() => (window as unknown as { __xss?: unknown }).__xss),
        ).toBeUndefined();
        expect(await page.locator('[data-testid="alert-sound-live"] img').count()).toBe(0);

        await outsiderPage.waitForTimeout(5_000);
        const other = await recorded(outsiderPage);
        expect(other.notifications, 'the outsider is notified of nothing').toEqual([]);
        expect(criticalSequences(other, since), 'the outsider hears nothing').toBe(0);
      } finally {
        await deleteRuleQuietly(api, ruleId);
        await outsiderContext.close();
        if (userId !== '') {
          await admin.request('DELETE', `/admin/users/${encodeURIComponent(userId)}`, {
            expect: [204, 404],
          });
        }
      }
    },
  );
});
