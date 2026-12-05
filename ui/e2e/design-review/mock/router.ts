// SPDX-License-Identifier: Apache-2.0
//
// Installs the example API on a page (ADR-0010 C-283 (2)): every /api/v1 request is answered by the
// area modules through page.route, the /ws socket by the docs/14 §5 stub of the E2E suite
// (e2e/fixtures/wsProtocol.ts: acks and pongs, no pushes). Nothing reaches a network; a request
// without a handler gets 404 not_found and is listed in the capture index so that the fixtures can
// be completed.
import type { Page } from '@playwright/test';

import { WsConnectionState } from '../../fixtures/wsProtocol';

import { adminRoutes } from './admin';
import { apmRoutes, type SessionOptions } from './apm';
import { failure, match, type MockReply, type MockRequest, type Route } from './http';
import { opsRoutes } from './ops';

/** The /ws socket (e2e/fixtures/ws.ts WS_URL). */
const WS_URL = /^wss?:\/\/[^/]+\/ws(\?.*)?$/;

/** What a capture shows: the signed-in role, and empty or failing answers for some paths. */
export interface Scenario {
  readonly signedIn?: boolean;
  readonly role?: SessionOptions['role'];
  readonly needsSetup?: boolean;
  /** Paths (regular expressions on "METHOD /api/v1/...") whose list answers come back empty. */
  readonly empty?: readonly RegExp[];
  /** Paths whose answers fail with 500 internal_error. */
  readonly error?: readonly RegExp[];
  /** Pads GET /overview to this many applications (the 30-row table of T-E2E-090). */
  readonly overviewApps?: number;
}

/** GET /overview with its application list repeated up to `count` rows (new ids and names). */
function padded(reply: MockReply, count: number): MockReply {
  const body = reply.body as { data: { apps: { app_id: number; name: string }[] } };
  const apps = body.data.apps;
  const out = [...apps];
  for (let i = apps.length; i < count; i += 1) {
    const base = apps[i % apps.length];
    if (base !== undefined) {
      out.push({ ...base, app_id: 100 + i, name: `${base.name}-${String(i)}` });
    }
  }
  return { ...reply, body: { ...body, data: { ...body.data, apps: out } } };
}

export interface MockLog {
  /** "METHOD /path" of requests without a handler. */
  readonly unhandled: string[];
  /** Number of answered requests. */
  answered: number;
  /** Date.now() of the last API request (the capture waits for a quiet period). */
  lastActivity: number;
}

/** A list answer with its lists emptied (the top-level array, or the arrays of a data object). */
function emptied(reply: MockReply): MockReply {
  const body = reply.body as { data?: unknown; meta?: Record<string, unknown> } | null;
  if (body === null || typeof body !== 'object' || !('data' in body)) {
    return reply;
  }
  let data = body.data;
  if (Array.isArray(data)) {
    data = [];
  } else if (data !== null && typeof data === 'object') {
    data = Object.fromEntries(Object.entries(data).map(([k, v]) => [k, Array.isArray(v) ? [] : v]));
  }
  return { ...reply, body: { ...body, data, meta: { ...body.meta, total: 0, shown: 0 } } };
}

const NONCE = 'designReviewNonce0123456789';

/** server/.../CspPolicy.java header() without the report endpoints. */
function serverCsp(host: string): string {
  const n = `'nonce-${NONCE}'`;
  return [
    "default-src 'self'",
    `script-src 'self' ${n} 'strict-dynamic'`,
    `style-src 'self' ${n}`,
    "img-src 'self' data: blob:",
    "font-src 'self'",
    `connect-src 'self' ws://${host}`,
    "worker-src 'self' blob:",
    "object-src 'none'",
    "base-uri 'self'",
    "form-action 'self'",
    "frame-ancestors 'none'",
  ].join('; ');
}

export async function installMock(page: Page, scenario: Scenario = {}): Promise<MockLog> {
  const session: SessionOptions = {
    signedIn: scenario.signedIn ?? true,
    role: scenario.role ?? 'admin',
    needsSetup: scenario.needsSetup ?? false,
  };
  const routes: Route[] = [...apmRoutes(session), ...opsRoutes(), ...adminRoutes()];
  const log: MockLog = { unhandled: [], answered: 0, lastActivity: Date.now() };

  await page.route(/\/api\/v1\//, async (r) => {
    const req = r.request();
    const url = new URL(req.url());
    const method = req.method();
    const key = `${method} ${url.pathname}`;
    log.lastActivity = Date.now();
    let body: unknown = null;
    const raw = req.postData();
    if (raw !== null && raw !== '') {
      try {
        body = JSON.parse(raw) as unknown;
      } catch {
        body = raw;
      }
    }
    const found = match(routes, method, url.pathname);
    let reply: MockReply;
    if (scenario.error?.some((re) => re.test(key)) === true) {
      reply = failure(
        500,
        'internal_error',
        'The server could not answer (design review error state)',
      );
    } else if (found === null) {
      if (method === 'GET') {
        log.unhandled.push(key);
        reply = failure(404, 'not_found');
      } else {
        // State changes are not part of a capture: accept them without a body.
        reply = { status: 204, body: null };
      }
    } else {
      const request: MockRequest = {
        method,
        path: url.pathname,
        query: url.searchParams,
        body,
        params: found.params,
      };
      try {
        reply = found.route.handler(request);
      } catch (error) {
        log.unhandled.push(`${key} (handler error: ${String(error)})`);
        reply = failure(500, 'internal_error');
      }
      if (scenario.empty?.some((re) => re.test(key)) === true) {
        reply = emptied(reply);
      }
      if (scenario.overviewApps !== undefined && key === 'GET /api/v1/overview') {
        reply = padded(reply, scenario.overviewApps);
      }
    }
    log.answered += 1;
    await r.fulfill({
      status: reply.status,
      contentType: reply.contentType ?? 'application/json',
      headers: { 'Cache-Control': 'no-store', ...reply.headers },
      body: reply.status === 204 ? '' : JSON.stringify(reply.body),
    });
  });

  if (process.env.DESIGN_REVIEW_SERVER !== 'dev') {
    // The server's IndexHtmlTemplate and CSP (docs/16 §9.9): a per-request nonce in the csp-nonce
    // meta and the script tags, `style-src 'self' 'nonce-N'`. Ant Design's style tags take the
    // nonce from the meta; without it (plain vite preview) they would be blocked and the screens
    // would render unstyled.
    await page.route(
      (url) => !url.pathname.startsWith('/api/') && !url.pathname.startsWith('/assets/'),
      async (r) => {
        if (r.request().resourceType() !== 'document') {
          await r.fallback();
          return;
        }
        const response = await r.fetch();
        const html = (await response.text())
          .replace(
            '<meta name="csp-nonce" content="" />',
            `<meta name="csp-nonce" content="${NONCE}" />`,
          )
          .replace(/<script /g, `<script nonce="${NONCE}" `);
        const origin = new URL(r.request().url()).host;
        await r.fulfill({
          response,
          body: html,
          headers: { ...response.headers(), 'content-security-policy': serverCsp(origin) },
        });
      },
    );
  }

  await page.routeWebSocket(WS_URL, (ws) => {
    const state = new WsConnectionState();
    ws.onMessage((message) => {
      for (const frame of state.receive(message)) {
        ws.send(frame);
      }
    });
  });
  return log;
}
