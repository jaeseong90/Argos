// SPDX-License-Identifier: Apache-2.0
//
// API fixtures of the SLO screens (ADR-0010 C-285 (9)): an SLO, its status and detail, the hourly
// series and the application list.

/** The status of an SLO; `patch` replaces fields. */
export function statusBody(patch: Record<string, unknown> = {}): Record<string, unknown> {
  return {
    state: 'at_risk',
    sli: 0.9985,
    total: 100_000,
    good: 99_850,
    bad: 150,
    allowed_bad: 100,
    budget_remaining: -0.5,
    burn_rates: { '5m': 20, '30m': 8, '1h': 15.2, '6h': 3, '24h': 1.4 },
    window_from: '2026-11-08T10:00:00Z',
    window_to: '2026-12-06T10:38:00Z',
    evaluated_at: '2026-12-06T10:37:00Z',
    ...patch,
  };
}

/** One SLO as the API returns it; `patch` replaces top-level fields. */
export function sloBody(patch: Record<string, unknown> = {}): Record<string, unknown> {
  return {
    id: 7,
    name: 'Checkout availability',
    description: null,
    app_id: 3,
    app_name: 'shop',
    app_env: 'prod',
    service_id: '18446744073709551615',
    service_name: 'POST /checkout',
    env: null,
    sli_type: 'availability',
    latency_threshold: null,
    target_percent: 99.9,
    window_days: 28,
    team_id: null,
    team_name: null,
    max_burn_rate: 1000,
    status: statusBody(),
    created_at: '2026-12-01T00:00:00Z',
    updated_at: '2026-12-01T00:00:00Z',
    ...patch,
  };
}

/** The detail of an SLO. */
export function detailBody(
  slo: Record<string, unknown> = sloBody(),
  rules: Record<string, unknown>[] = [],
  apdex: number | null = null,
): Record<string, unknown> {
  return { slo, rules, apdex_t_ms: apdex };
}

/** 24 hourly points: 1,000 requests each, 2 bad in the last 4 hours. */
export function seriesBody(): Record<string, unknown> {
  const start = Date.parse('2026-12-05T11:00:00Z');
  const points: Record<string, unknown>[] = [];
  let bad = 0;
  for (let i = 0; i < 24; i += 1) {
    const hourBad = i >= 20 ? 2 : 0;
    bad += hourBad;
    points.push({
      ts: new Date(start + i * 3_600_000).toISOString(),
      total: 1_000,
      bad: hourBad,
      sli: 1 - hourBad / 1_000,
      budget_remaining: 1 - bad / 24,
    });
  }
  return {
    from: '2026-12-05T11:00:00Z',
    to: '2026-12-06T10:38:00Z',
    step_seconds: 3600,
    points,
  };
}

export function appsBody(): Record<string, unknown>[] {
  return [
    {
      app_id: 3,
      name: 'shop',
      env: 'prod',
      group: null,
      instances_total: 1,
      instances_up: 1,
      registration_policy: 'auto',
      recommended_rules_applied: true,
      last_seen_at: null,
      apdex_t_ms: 500,
      tokens_active: 1,
    },
  ];
}
