// SPDX-License-Identifier: Apache-2.0
//
// Request routing of the design review harness: "METHOD /api/v1/path/{param}" patterns mapped to
// handlers that return the docs/14 §2.5 envelope (or another body). The handlers live in the area
// modules (apm.ts, ops.ts, admin.ts); router.ts installs them on a page.
import { iso, NOW, type Schemas } from './world';

export interface MockRequest {
  readonly method: string;
  readonly path: string;
  readonly query: URLSearchParams;
  readonly body: unknown;
  readonly params: Readonly<Record<string, string>>;
}

export interface MockReply {
  readonly status: number;
  readonly body: unknown;
  readonly headers?: Readonly<Record<string, string>>;
  readonly contentType?: string;
}

export type Handler = (request: MockRequest) => MockReply;

export interface Route {
  readonly method: string;
  readonly pattern: string;
  readonly regex: RegExp;
  readonly names: readonly string[];
  readonly handler: Handler;
}

type Meta = Partial<Schemas['QueryMeta']>;

let requestCounter = 0;

/** The docs/14 §2.5 response meta. */
export function meta(extra: Meta = {}): Schemas['QueryMeta'] {
  requestCounter += 1;
  return {
    request_id: `req-dr-${String(requestCounter).padStart(5, '0')}`,
    generated_at: iso(NOW),
    ...extra,
  };
}

/** A 200 envelope. */
export function ok(data: unknown, extra: Meta = {}): MockReply {
  return { status: 200, body: { data, meta: meta(extra) } };
}

/** A 202 envelope. */
export function accepted(data: unknown): MockReply {
  return { status: 202, body: { data, meta: meta() } };
}

/** 204 without a body. */
export function noContent(): MockReply {
  return { status: 204, body: null };
}

/** The docs/14 §2.6 error body. */
export function failure(status: number, code: string, message = code): MockReply {
  requestCounter += 1;
  return {
    status,
    body: {
      error: {
        code,
        message,
        details: [],
        request_id: `req-dr-err-${String(requestCounter).padStart(5, '0')}`,
      },
    },
  };
}

/** Builds a route from "METHOD /api/v1/path/{param}". */
export function route(spec: string, handler: Handler): Route {
  const [method, pattern] = spec.split(' ') as [string, string];
  const names: string[] = [];
  const source = pattern
    .replace(/[.*+?^$()|[\]\\]/g, '\\$&')
    .replace(/\{([A-Za-z]+)\}/g, (_, n: string) => {
      names.push(n);
      return '([^/]+)';
    });
  return { method, pattern, regex: new RegExp(`^${source}$`), names, handler };
}

/** The route that answers a request, with its path parameters. */
export function match(
  routes: readonly Route[],
  method: string,
  path: string,
): { route: Route; params: Record<string, string> } | null {
  for (const r of routes) {
    if (r.method !== method) {
      continue;
    }
    const m = r.regex.exec(path);
    if (m !== null) {
      const params: Record<string, string> = {};
      r.names.forEach((name, i) => {
        params[name] = decodeURIComponent(m[i + 1] ?? '');
      });
      return { route: r, params };
    }
  }
  return null;
}

/** A numeric path parameter. */
export function num(request: MockRequest, name: string, fallback = 1): number {
  const value = Number.parseInt(request.params[name] ?? '', 10);
  return Number.isFinite(value) ? value : fallback;
}
