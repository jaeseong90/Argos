// SPDX-License-Identifier: Apache-2.0
//
// The example world of the design review harness (ADR-0010 C-283 (2)): applications, instances,
// services, SQL, external hosts and error groups that look like a real Korean commerce shop (long
// service names, long SQL, Korean and English messages, many rows). Everything is deterministic: a
// fixed clock (NOW) and a seeded generator, so two runs give the same screenshots.
import type { components } from '../../../src/api/generated/schema';
import { untrusted, type Untrusted } from '../../../src/api/untrusted';

export type Schemas = components['schemas'];

/** The page clock of every capture: 2026-12-04 14:30 KST (05:30 UTC). */
export const NOW = Date.parse('2026-12-04T05:30:00.000Z');
export const MINUTE = 60_000;
export const HOUR = 60 * MINUTE;
export const DAY = 24 * HOUR;

/** A collected string (the contract brands them Untrusted). */
export const u = (value: string): Untrusted => untrusted(value);

export const iso = (ms: number): string => new Date(ms).toISOString();

/** A small seeded generator (mulberry32): same seed, same numbers. */
export function rng(seed: number): () => number {
  let a = seed >>> 0;
  return () => {
    a = (a + 0x6d2b79f5) >>> 0;
    let t = a;
    t = Math.imul(t ^ (t >>> 15), t | 1);
    t ^= t + Math.imul(t ^ (t >>> 7), t | 61);
    return ((t ^ (t >>> 14)) >>> 0) / 4294967296;
  };
}

/** A stable 32-bit hash of a string (seeds per entity). */
export function hash(text: string): number {
  let h = 2166136261;
  for (let i = 0; i < text.length; i += 1) {
    h ^= text.charCodeAt(i);
    h = Math.imul(h, 16777619);
  }
  return h >>> 0;
}

export function round(value: number, digits = 0): number {
  const f = 10 ** digits;
  return Math.round(value * f) / f;
}

/** The query range of a request and its bucket grid (at most ~60 buckets). */
export interface Grid {
  readonly from: number;
  readonly to: number;
  readonly step: number;
  readonly ts: string[];
  readonly starts: number[];
}

const STEPS = [10_000, 60_000, 300_000, 600_000, 1_800_000, HOUR, 6 * HOUR, DAY];

export function gridOf(from: number, to: number, maxBuckets = 60): Grid {
  const span = Math.max(to - from, MINUTE);
  const step = STEPS.find((s) => span / s <= maxBuckets) ?? DAY;
  const first = Math.floor(from / step) * step;
  const starts: number[] = [];
  for (let t = first; t < to && starts.length < 400; t += step) {
    starts.push(t);
  }
  return { from, to, step, ts: starts.map(iso), starts };
}

/** from/to of a query string (ISO), defaulting to the hour before NOW. */
export function rangeOf(query: URLSearchParams, defaultMs = HOUR): { from: number; to: number } {
  const to = Date.parse(query.get('to') ?? '') || NOW;
  const from = Date.parse(query.get('from') ?? '') || to - defaultMs;
  return { from, to };
}

export function gridOfQuery(query: URLSearchParams, maxBuckets = 60, defaultMs = HOUR): Grid {
  const { from, to } = rangeOf(query, defaultMs);
  return gridOf(from, to, maxBuckets);
}

/**
 * A plausible metric series: a base level with a slow daily-ish wave, noise and an optional
 * incident (a bump over a few buckets). `gaps` are bucket indexes with no data (null).
 */
export function wave(
  seed: string,
  n: number,
  base: number,
  opts: {
    readonly noise?: number;
    readonly amplitude?: number;
    readonly spike?: { readonly at: number; readonly width: number; readonly factor: number };
    readonly gaps?: readonly number[];
    readonly digits?: number;
    readonly min?: number;
    readonly max?: number;
  } = {},
): (number | null)[] {
  const r = rng(hash(seed));
  const noise = opts.noise ?? 0.08;
  const amplitude = opts.amplitude ?? 0.12;
  const phase = r() * Math.PI * 2;
  return Array.from({ length: n }, (_, i) => {
    if (opts.gaps?.includes(i) === true) {
      return null;
    }
    let v = base * (1 + amplitude * Math.sin(phase + (i / Math.max(n, 1)) * Math.PI * 2));
    v *= 1 + (r() - 0.5) * 2 * noise;
    if (opts.spike !== undefined) {
      const d = i - opts.spike.at;
      if (d >= 0 && d < opts.spike.width) {
        v *= opts.spike.factor * (1 - d / (opts.spike.width * 1.6));
      }
    }
    if (opts.min !== undefined) {
      v = Math.max(opts.min, v);
    }
    if (opts.max !== undefined) {
      v = Math.min(opts.max, v);
    }
    return round(v, opts.digits ?? 2);
  });
}

// ---------------------------------------------------------------------------------------------
// Applications and instances

export type State = 'UP' | 'WARN' | 'STALE' | 'DOWN';

export interface AppDef {
  readonly id: number;
  readonly name: string;
  readonly env: string;
  readonly group: string | null;
  readonly kinds: readonly ('HTTP' | 'BATCH' | 'MESSAGE')[];
  readonly status: State;
  readonly tps: number | null;
  readonly p95: number | null;
  readonly errorRate: number | null;
  readonly active: number | null;
  readonly instances: readonly InstanceDef[];
  readonly firing: { readonly critical: number; readonly warn: number };
  readonly version: string;
}

export interface InstanceDef {
  readonly id: number;
  readonly appId: number;
  readonly name: string;
  readonly host: string;
  readonly state: State;
  readonly warn: readonly string[];
}

function pods(appId: number, base: string, states: readonly State[]): InstanceDef[] {
  const suffixes = ['x2k4p', 'm8qzt', 'h7wn2', 'r4c9d', 'b6tj1', 'q3vxz', 'n5fgy', 'k1mzs'];
  return states.map((state, i) => ({
    id: appId * 100 + i + 1,
    appId,
    name: `${base}-7d9f8c6b5-${suffixes[i % suffixes.length] ?? 'z'}`,
    host: `ip-10-20-${String(30 + i)}-${String(100 + appId * 3 + i)}.ap-northeast-2.compute.internal`,
    state,
    warn: state === 'WARN' ? ['clock_skew', 'drops'] : [],
  }));
}

const STATE_RANK: Readonly<Record<State, number>> = { DOWN: 0, STALE: 1, WARN: 2, UP: 3 };

/**
 * The application state the server reports (GET /overview `status`, OverviewService): the worst
 * state of its instances (DOWN, then STALE, then WARN, then UP; DOWN without instances), so the
 * overview and the dashboard header agree like they do against a real server (audit A-03).
 */
export function appState(app: AppDef): State {
  let worst: State | null = null;
  for (const instance of app.instances) {
    if (worst === null || STATE_RANK[instance.state] < STATE_RANK[worst]) {
      worst = instance.state;
    }
  }
  return worst ?? 'DOWN';
}

/** Instances counted as up by the server: UP and WARN. */
export function upInstances(app: AppDef): number {
  return app.instances.filter((i) => i.state === 'UP' || i.state === 'WARN').length;
}

export const APPS: readonly AppDef[] = [
  {
    id: 1,
    name: 'order-api',
    env: 'prod',
    group: 'commerce',
    kinds: ['HTTP', 'BATCH'],
    status: 'WARN',
    tps: 182.4,
    p95: 412,
    errorRate: 0.0123,
    active: 14,
    instances: pods(1, 'order-api', ['UP', 'UP', 'WARN', 'UP', 'STALE', 'UP']),
    firing: { critical: 1, warn: 2 },
    version: '2026.12.03-rc2+build.1842',
  },
  {
    id: 2,
    name: 'payment-gateway-service',
    env: 'prod',
    group: 'commerce',
    kinds: ['HTTP'],
    status: 'DOWN',
    tps: 96.2,
    p95: 1865,
    errorRate: 0.0841,
    active: 37,
    instances: pods(2, 'payment-gateway-service', ['UP', 'DOWN', 'UP', 'UP']),
    firing: { critical: 2, warn: 1 },
    version: '5.14.0',
  },
  {
    id: 3,
    name: 'member-auth',
    env: 'prod',
    group: 'platform',
    kinds: ['HTTP'],
    status: 'UP',
    tps: 1248.7,
    p95: 38,
    errorRate: 0.0004,
    active: 3,
    instances: pods(3, 'member-auth', ['UP', 'UP', 'UP', 'UP', 'UP', 'UP', 'UP', 'UP']),
    firing: { critical: 0, warn: 0 },
    version: '3.8.2',
  },
  {
    id: 4,
    name: 'catalog-search-indexer-batch',
    env: 'prod',
    group: 'catalog',
    kinds: ['BATCH'],
    status: 'UP',
    tps: 0.4,
    p95: 48_200,
    errorRate: 0,
    active: 1,
    instances: pods(4, 'catalog-search-indexer', ['UP', 'UP']),
    firing: { critical: 0, warn: 0 },
    version: '1.22.0',
  },
  {
    id: 5,
    name: 'settlement-batch',
    env: 'prod',
    group: '정산',
    kinds: ['BATCH'],
    status: 'STALE',
    tps: null,
    p95: null,
    errorRate: null,
    active: null,
    instances: pods(5, 'settlement-batch', ['STALE']),
    firing: { critical: 0, warn: 1 },
    version: '0.9.7',
  },
  {
    id: 6,
    name: 'order-api',
    env: 'stage',
    group: 'commerce',
    kinds: ['HTTP'],
    status: 'UP',
    tps: 3.1,
    p95: 220,
    errorRate: 0.002,
    active: 0,
    instances: pods(6, 'order-api-stage', ['UP', 'UP']),
    firing: { critical: 0, warn: 0 },
    version: '2026.12.04-SNAPSHOT',
  },
  {
    id: 7,
    name: 'admin-backoffice',
    env: 'prod',
    group: 'platform',
    kinds: ['HTTP'],
    status: 'UP',
    tps: 4.8,
    p95: 940,
    errorRate: 0.0061,
    active: 2,
    instances: pods(7, 'admin-backoffice', ['UP', 'UP']),
    firing: { critical: 0, warn: 0 },
    version: '7.1.0',
  },
  {
    id: 8,
    name: 'notification-dispatcher',
    env: 'prod',
    group: 'platform',
    kinds: ['HTTP', 'MESSAGE'],
    status: 'UP',
    tps: 66.3,
    p95: 115,
    errorRate: 0.0002,
    active: 1,
    instances: pods(8, 'notification-dispatcher', ['UP', 'UP', 'UP']),
    firing: { critical: 0, warn: 0 },
    version: '4.0.3',
  },
  {
    id: 9,
    name: 'inventory-service',
    env: 'prod',
    group: 'commerce',
    kinds: ['HTTP'],
    status: 'UP',
    tps: 412.9,
    p95: 64,
    errorRate: 0.0011,
    active: 5,
    instances: pods(9, 'inventory-service', ['UP', 'UP', 'UP', 'UP']),
    firing: { critical: 0, warn: 0 },
    version: '2.3.11',
  },
  {
    id: 10,
    name: 'legacy-erp-bridge',
    env: 'prod',
    group: '정산',
    kinds: ['HTTP'],
    status: 'UP',
    tps: 0.9,
    p95: 3_420,
    errorRate: 0.018,
    active: 1,
    instances: pods(10, 'legacy-erp-bridge', ['UP']),
    firing: { critical: 0, warn: 1 },
    version: '1.0.0-hotfix3',
  },
  {
    id: 11,
    name: 'coupon-promotion-engine',
    env: 'prod',
    group: 'marketing',
    kinds: ['HTTP'],
    status: 'UP',
    tps: 230.5,
    p95: 152,
    errorRate: 0.0034,
    active: 4,
    instances: pods(11, 'coupon-promotion-engine', ['UP', 'UP', 'UP']),
    firing: { critical: 0, warn: 0 },
    version: '6.2.0',
  },
  {
    id: 12,
    name: 'member-auth',
    env: 'stage',
    group: 'platform',
    kinds: ['HTTP'],
    status: 'UP',
    tps: 0.2,
    p95: 41,
    errorRate: 0,
    active: 0,
    instances: pods(12, 'member-auth-stage', ['UP']),
    firing: { critical: 0, warn: 0 },
    version: '3.9.0-SNAPSHOT',
  },
];

export const PRIMARY = APPS[0] as AppDef;

export function appById(id: number): AppDef {
  return APPS.find((a) => a.id === id) ?? PRIMARY;
}

export function instanceById(id: number): InstanceDef {
  for (const app of APPS) {
    const found = app.instances.find((i) => i.id === id);
    if (found !== undefined) {
      return found;
    }
  }
  return PRIMARY.instances[0] as InstanceDef;
}

// ---------------------------------------------------------------------------------------------
// Services, SQL, external hosts and error groups (per application, the same lists for all)

/** 64-bit ids are strings in the contract. */
export const bigId = (n: number): string => String(7_312_345_678_901_000_000n + BigInt(n));

export interface ServiceDef {
  readonly id: string;
  readonly name: string;
  readonly share: number;
  readonly p95: number;
  readonly errorRate: number;
}

export const SERVICES: readonly ServiceDef[] = [
  { id: bigId(1), name: 'GET /api/v1/orders/{orderId}', share: 0.24, p95: 182, errorRate: 0.002 },
  { id: bigId(2), name: 'POST /api/v1/orders/checkout', share: 0.11, p95: 1240, errorRate: 0.031 },
  {
    id: bigId(3),
    name: 'GET /api/v1/members/{memberId}/coupons/available',
    share: 0.14,
    p95: 365,
    errorRate: 0.004,
  },
  {
    id: bigId(4),
    name: 'POST /api/v1/payments/{paymentKey}/confirm',
    share: 0.06,
    p95: 2410,
    errorRate: 0.067,
  },
  {
    id: bigId(5),
    name: 'GET /api/v2/catalog/products/search',
    share: 0.18,
    p95: 96,
    errorRate: 0.0008,
  },
  {
    id: bigId(6),
    name: 'GET /api/v1/partners/{partnerId}/settlements/{settlementId}/line-items/export.csv',
    share: 0.004,
    p95: 18_400,
    errorRate: 0.12,
  },
  {
    id: bigId(7),
    name: 'PUT /api/v1/carts/{cartId}/items',
    share: 0.09,
    p95: 140,
    errorRate: 0.001,
  },
  { id: bigId(8), name: 'GET /actuator/health', share: 0.05, p95: 3, errorRate: 0 },
  {
    id: bigId(9),
    name: 'DELETE /api/v1/carts/{cartId}/items/{itemId}',
    share: 0.03,
    p95: 88,
    errorRate: 0,
  },
  {
    id: bigId(10),
    name: 'GET /api/v1/orders/{orderId}/delivery-tracking',
    share: 0.04,
    p95: 640,
    errorRate: 0.009,
  },
  {
    id: bigId(11),
    name: 'POST /api/v1/orders/{orderId}/cancel',
    share: 0.012,
    p95: 980,
    errorRate: 0.022,
  },
  { id: bigId(12), name: 'GET /api/v1/members/me', share: 0.03, p95: 45, errorRate: 0 },
  { id: bigId(13), name: 'OrderSettlementJob.run', share: 0.0006, p95: 48_200, errorRate: 0 },
  {
    id: bigId(14),
    name: 'POST /internal/webhooks/toss-payments/virtual-account/deposit',
    share: 0.002,
    p95: 510,
    errorRate: 0.004,
  },
];

export interface SqlDef {
  readonly id: string;
  readonly text: string;
  readonly db: number;
  readonly share: number;
  readonly p95: number;
  readonly errors: number;
}

export const DBS: readonly Schemas['DbTarget'][] = [
  {
    db_id: '18446744073709551001',
    target: u('mysql://order-db-primary.cluster-c9xq.ap-northeast-2.rds.amazonaws.com:3306/order'),
    host: u('order-db-primary.cluster-c9xq.ap-northeast-2.rds.amazonaws.com'),
    name: u('order'),
    vendor: u('mysql'),
  },
  {
    db_id: '18446744073709551002',
    target: u('postgresql://member-db.internal:5432/member'),
    host: u('member-db.internal'),
    name: u('member'),
    vendor: u('postgresql'),
  },
  {
    db_id: '18446744073709551003',
    target: u('oracle:thin:@//erp-ora-scan.corp.local:1521/ERPPRD'),
    host: u('erp-ora-scan.corp.local'),
    name: u('ERPPRD'),
    vendor: u('oracle'),
  },
];

export const SQLS: readonly SqlDef[] = [
  {
    id: bigId(101),
    text: 'SELECT o.order_id, o.member_id, o.status, o.total_amount, o.created_at, oi.product_id, oi.quantity, oi.unit_price, p.product_name, p.category_code FROM orders o INNER JOIN order_items oi ON oi.order_id = o.order_id LEFT JOIN products p ON p.product_id = oi.product_id WHERE o.member_id = ? AND o.created_at >= ? ORDER BY o.created_at DESC LIMIT ?',
    db: 0,
    share: 0.31,
    p95: 48,
    errors: 0,
  },
  {
    id: bigId(102),
    text: 'UPDATE orders SET status = ?, updated_at = NOW(), version = version + 1 WHERE order_id = ? AND version = ?',
    db: 0,
    share: 0.12,
    p95: 12,
    errors: 3,
  },
  {
    id: bigId(103),
    text: 'SELECT c.coupon_id, c.name, c.discount_type, c.discount_rate, c.max_discount_amount, c.valid_until FROM member_coupons mc JOIN coupons c ON c.coupon_id = mc.coupon_id WHERE mc.member_id = ? AND mc.used_at IS NULL AND c.valid_until > ? AND c.min_order_amount <= ?',
    db: 1,
    share: 0.18,
    p95: 210,
    errors: 0,
  },
  {
    id: bigId(104),
    text: 'INSERT INTO payment_attempts (payment_key, order_id, amount, method, status, requested_at) VALUES (?, ?, ?, ?, ?, ?)',
    db: 0,
    share: 0.05,
    p95: 9,
    errors: 0,
  },
  {
    id: bigId(105),
    text: 'SELECT * FROM settlement_line_items WHERE partner_id = ? AND settlement_id = ? ORDER BY line_no',
    db: 2,
    share: 0.08,
    p95: 6_240,
    errors: 12,
  },
  {
    id: bigId(106),
    text: 'SELECT COUNT(*) FROM order_items WHERE order_id = ?',
    db: 0,
    share: 0.14,
    p95: 2,
    errors: 0,
  },
  {
    id: bigId(107),
    text: '/* OrderRepository.findDeliveryTracking */ SELECT d.delivery_id, d.carrier_code, d.tracking_no, d.status, h.event_code, h.event_at, h.location_name FROM deliveries d LEFT JOIN delivery_history h ON h.delivery_id = d.delivery_id WHERE d.order_id = ? ORDER BY h.event_at DESC',
    db: 0,
    share: 0.04,
    p95: 88,
    errors: 0,
  },
  {
    id: bigId(108),
    text: 'MERGE INTO ERP_SETTLEMENT_SUMMARY T USING (SELECT ? AS PARTNER_ID, ? AS SETTLE_YM FROM DUAL) S ON (T.PARTNER_ID = S.PARTNER_ID AND T.SETTLE_YM = S.SETTLE_YM) WHEN MATCHED THEN UPDATE SET T.AMOUNT = T.AMOUNT + ? WHEN NOT MATCHED THEN INSERT (PARTNER_ID, SETTLE_YM, AMOUNT) VALUES (S.PARTNER_ID, S.SETTLE_YM, ?)',
    db: 2,
    share: 0.01,
    p95: 1_820,
    errors: 1,
  },
];

export interface HostDef {
  readonly id: string;
  readonly host: string;
  readonly path: string | null;
  readonly share: number;
  readonly p95: number;
  readonly errors: number;
  readonly timeouts: number;
}

export const HOSTS: readonly HostDef[] = [
  {
    id: '201',
    host: 'https://api.tosspayments.com:443',
    path: '/v1/payments/{paymentKey}/confirm',
    share: 0.22,
    p95: 1_940,
    errors: 41,
    timeouts: 17,
  },
  {
    id: '202',
    host: 'http://inventory-service.prod.svc.cluster.local:8080',
    path: '/api/v1/stocks/{sku}/reserve',
    share: 0.41,
    p95: 64,
    errors: 2,
    timeouts: 0,
  },
  {
    id: '203',
    host: 'https://kapi.kakao.com:443',
    path: '/v2/api/talk/memo/default/send',
    share: 0.07,
    p95: 320,
    errors: 0,
    timeouts: 0,
  },
  {
    id: '204',
    host: 'http://coupon-promotion-engine.prod.svc.cluster.local:8080',
    path: '/internal/coupons/{couponId}/validate',
    share: 0.23,
    p95: 152,
    errors: 5,
    timeouts: 1,
  },
  {
    id: '205',
    host: 'http://legacy-erp-bridge.corp.local:8080',
    path: null,
    share: 0.02,
    p95: 3_420,
    errors: 9,
    timeouts: 4,
  },
  {
    id: '206',
    host: 'https://hooks.slack.com:443',
    path: '/services/{id}',
    share: 0.01,
    p95: 210,
    errors: 0,
    timeouts: 0,
  },
];

export interface ErrorDef {
  readonly id: string;
  readonly cls: string;
  readonly message: string;
  readonly frame: string;
  readonly count: number;
  readonly isNew: boolean;
  readonly status: 'open' | 'resolved' | 'ignored';
  readonly regressed: boolean;
}

export const ERRORS: readonly ErrorDef[] = [
  {
    id: bigId(301),
    cls: 'java.sql.SQLTransientConnectionException',
    message: 'HikariPool-1 - Connection is not available, request timed out after 30000ms.',
    frame: 'com.zaxxer.hikari.pool.HikariPool.createTimeoutException(HikariPool.java:696)',
    count: 1_284,
    isNew: false,
    status: 'open',
    regressed: false,
  },
  {
    id: bigId(302),
    cls: 'org.springframework.web.client.ResourceAccessException',
    message:
      'I/O error on POST request for "https://api.tosspayments.com/v1/payments/{paymentKey}/confirm": Read timed out',
    frame: 'com.example.order.payment.TossPaymentClient.confirm(TossPaymentClient.java:142)',
    count: 412,
    isNew: true,
    status: 'open',
    regressed: false,
  },
  {
    id: bigId(303),
    cls: 'java.lang.IllegalStateException',
    message:
      '주문 상태가 결제 대기(PAYMENT_PENDING)가 아니어서 승인할 수 없습니다. orderId=?, status=?',
    frame: 'com.example.order.domain.Order.approvePayment(Order.java:318)',
    count: 96,
    isNew: false,
    status: 'resolved',
    regressed: true,
  },
  {
    id: bigId(304),
    cls: 'java.lang.NullPointerException',
    message:
      'Cannot invoke "com.example.member.coupon.Coupon.getDiscountRate()" because "coupon" is null',
    frame: 'com.example.order.pricing.DiscountCalculator.apply(DiscountCalculator.java:77)',
    count: 37,
    isNew: true,
    status: 'open',
    regressed: false,
  },
  {
    id: bigId(305),
    cls: 'org.springframework.dao.OptimisticLockingFailureException',
    message:
      'Row was updated or deleted by another transaction (or unsaved-value mapping was incorrect)',
    frame: 'com.example.order.application.OrderService.changeStatus(OrderService.java:204)',
    count: 18,
    isNew: false,
    status: 'ignored',
    regressed: false,
  },
  {
    id: bigId(306),
    cls: 'com.example.common.error.BusinessException',
    message: '쿠폰 사용 기간이 만료되었습니다. (couponId=?, validUntil=?)',
    frame: 'com.example.order.coupon.CouponValidator.validate(CouponValidator.java:58)',
    count: 241,
    isNew: false,
    status: 'open',
    regressed: false,
  },
  {
    id: bigId(307),
    cls: 'java.net.SocketTimeoutException',
    message: 'connect timed out',
    frame: 'sun.nio.ch.NioSocketImpl.timedFinishConnect(NioSocketImpl.java:546)',
    count: 9,
    isNew: false,
    status: 'open',
    regressed: false,
  },
];

export const SAMPLE_STACK: readonly string[] = [
  'org.springframework.web.client.ResourceAccessException: I/O error on POST request for "https://api.tosspayments.com/v1/payments/tgen_20261204142958Kx7/confirm": Read timed out',
  '\tat org.springframework.web.client.RestTemplate.createResourceAccessException(RestTemplate.java:915)',
  '\tat org.springframework.web.client.RestTemplate.doExecute(RestTemplate.java:895)',
  '\tat org.springframework.web.client.RestTemplate.execute(RestTemplate.java:790)',
  '\tat org.springframework.web.client.RestTemplate.postForEntity(RestTemplate.java:539)',
  '\tat com.example.order.payment.TossPaymentClient.confirm(TossPaymentClient.java:142)',
  '\tat com.example.order.payment.PaymentService.confirmPayment(PaymentService.java:88)',
  '\tat com.example.order.application.CheckoutFacade.checkout(CheckoutFacade.java:61)',
  '\tat com.example.order.api.OrderController.checkout(OrderController.java:119)',
  '\tat java.base/jdk.internal.reflect.DirectMethodHandleAccessor.invoke(DirectMethodHandleAccessor.java:103)',
  '\tat org.springframework.web.servlet.FrameworkServlet.service(FrameworkServlet.java:885)',
  '\tat org.apache.catalina.core.ApplicationFilterChain.doFilter(ApplicationFilterChain.java:140)',
  'Caused by: java.net.SocketTimeoutException: Read timed out',
  '\tat java.base/sun.nio.ch.NioSocketImpl.timedRead(NioSocketImpl.java:278)',
  '\tat java.base/sun.nio.ch.NioSocketImpl.implRead(NioSocketImpl.java:304)',
  '\tat java.base/java.net.Socket$SocketInputStream.read(Socket.java:1099)',
  '\t... 38 more',
];

/** Users of the admin and audit screens. */
export const USERS = [
  { id: 'u-0001', name: 'admin', roles: ['admin'] as const },
  { id: 'u-0002', name: 'kim.minjun', roles: ['operator'] as const },
  { id: 'u-0003', name: 'lee.seoyeon', roles: ['operator'] as const },
  { id: 'u-0004', name: 'park.jihoon', roles: ['viewer'] as const },
  { id: 'u-0005', name: 'sre-oncall-bot', roles: ['viewer'] as const },
  { id: 'u-0006', name: 'choi.yuna.contractor.longname', roles: ['viewer'] as const },
];

export const CHANNELS = [
  {
    id: '7d1c0000-0000-4000-8000-000000000001',
    name: '#ops-alerts (Slack)',
    type: 'slack' as const,
  },
  { id: '7d1c0000-0000-4000-8000-000000000002', name: '주문팀 당직 메일', type: 'email' as const },
  {
    id: '7d1c0000-0000-4000-8000-000000000003',
    name: 'PagerDuty webhook (prod critical)',
    type: 'webhook' as const,
  },
  {
    id: '7d1c0000-0000-4000-8000-000000000004',
    name: 'Legacy NOC webhook',
    type: 'webhook' as const,
  },
];

export const uuid = (n: number): string =>
  `5b0a${n.toString(16).padStart(4, '0')}-0000-4000-8000-${n.toString(16).padStart(12, '0')}`;
