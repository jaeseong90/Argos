// SPDX-License-Identifier: Apache-2.0
//
// Pure helpers of the SLO screens (docs/15 §9.19, ADR-0010 C-285 (9)): status counts and tones,
// value formatting (SLI and target as percentages with enough digits to tell 99.9% from 99.95%,
// remaining budget that may be negative, burn rates as multiples), the burn-rate level against
// the fast (14.4) and slow (6) alert thresholds, the chart series of the hourly window points and
// the editor's form state. No collected strings are built into markup here.
import {
  SLO_BURN_WINDOWS,
  SLO_FAST_BURN,
  SLO_SLOW_BURN,
  SLO_STATES,
  SLO_TARGET_MAX,
  SLO_TARGET_MIN,
  SLO_WINDOWS,
  type Slo,
  type SloInput,
  type SloLatencyThreshold,
  type SloSeries,
  type SloSliType,
  type SloState,
} from '../../api/slos';
import type { ChartMarker } from '../../charts/chartModel';
import { formatNumber, formatPercent } from '../../utils/format';

/** Counts of SLOs by state (every state present, 0 when none). */
export function countByState(slos: readonly Pick<Slo, 'status'>[]): Record<SloState, number> {
  const out: Record<SloState, number> = { exhausted: 0, at_risk: 0, healthy: 0, no_data: 0 };
  for (const slo of slos) {
    const state = slo.status.state;
    if (state in out) {
      out[state] += 1;
    }
  }
  return out;
}

/** The colour tone of a state (badges and the dashboard line). */
export function stateTone(state: SloState): 'critical' | 'warn' | 'ok' | 'muted' {
  switch (state) {
    case 'exhausted':
      return 'critical';
    case 'at_risk':
      return 'warn';
    case 'healthy':
      return 'ok';
    case 'no_data':
      return 'muted';
  }
}

/** Sort rank of a state, worst first. */
export function stateRank(state: SloState): number {
  return SLO_STATES.indexOf(state);
}

/**
 * A ratio as a percentage with digits enough for SLOs: two decimals, three when the value is at
 * or above 99.9% (99.95% must not read as 100%), cut rather than rounded (99.9996% never shows as
 * 100.000% or as above a 99.9996% target). Null stays null (no data, never 100%).
 */
export function formatSli(ratio: number | null | undefined, locale: string): string | null {
  if (ratio === null || ratio === undefined || !Number.isFinite(ratio)) {
    return null;
  }
  const digits = ratio >= 0.999 && ratio < 1 ? 3 : 2;
  const scale = 10 ** (digits + 2);
  const cut = Math.floor(ratio * scale + 1e-9) / scale;
  return formatPercent(cut, locale, digits);
}

/** A target in percent ("99.9%"). */
export function formatTarget(percent: number, locale: string): string {
  return `${formatNumber(percent, locale, 2)}%`;
}

/** The remaining budget as a percentage (negative when overspent), null without data. */
export function formatBudget(ratio: number | null | undefined, locale: string): string | null {
  if (ratio === null || ratio === undefined || !Number.isFinite(ratio)) {
    return null;
  }
  return `${formatNumber(Math.round(ratio * 1000) / 10, locale, 1)}%`;
}

/** A burn rate as a multiple ("×14.4"), null without data. */
export function formatBurn(rate: number | null | undefined, locale: string): string | null {
  if (rate === null || rate === undefined || !Number.isFinite(rate)) {
    return null;
  }
  const digits = rate >= 100 ? 0 : rate >= 10 ? 1 : 2;
  return `×${formatNumber(Number(rate.toFixed(digits)), locale, digits)}`;
}

/**
 * The level of a burn rate: `fast` at or above the fast alert threshold (14.4: 2% of a 30-day
 * budget in an hour), `slow` at or above the slow one (6), `over` above 1 (spending faster than
 * the budget allows), `ok` otherwise, null without data.
 */
export function burnLevel(rate: number | null | undefined): 'fast' | 'slow' | 'over' | 'ok' | null {
  if (rate === null || rate === undefined || !Number.isFinite(rate)) {
    return null;
  }
  if (rate >= SLO_FAST_BURN) {
    return 'fast';
  }
  if (rate >= SLO_SLOW_BURN) {
    return 'slow';
  }
  return rate > 1 ? 'over' : 'ok';
}

/** The burn rates of a status in API window order. */
export function burnRates(
  slo: Pick<Slo, 'status'>,
): { readonly window: (typeof SLO_BURN_WINDOWS)[number]; readonly rate: number | null }[] {
  const rates = slo.status.burn_rates;
  return SLO_BURN_WINDOWS.map((window) => ({ window, rate: rates[window] ?? null }));
}

/** The chart data of the hourly window points: SLI and target (ratios), remaining budget. */
export interface SloChartData {
  readonly ts: number[];
  readonly sli: (number | null)[];
  readonly target: number[];
  readonly budget: (number | null)[];
}

export function chartData(series: SloSeries, targetPercent: number): SloChartData {
  const ts: number[] = [];
  const sli: (number | null)[] = [];
  const target: number[] = [];
  const budget: (number | null)[] = [];
  for (const point of series.points) {
    const at = Date.parse(point.ts);
    if (!Number.isFinite(at)) {
      continue;
    }
    ts.push(at);
    sli.push(point.sli ?? null);
    target.push(targetPercent / 100);
    budget.push(point.budget_remaining ?? null);
  }
  return { ts, sli, target, budget };
}

/** Deploy markers of the window from the application's events. */
export function deployMarkers(
  events: readonly {
    event_id: string;
    ts: string;
    title?: string | null;
    version?: string | null;
  }[],
): ChartMarker[] {
  const out: ChartMarker[] = [];
  for (const event of events) {
    const ts = Date.parse(event.ts);
    if (Number.isFinite(ts)) {
      out.push({
        id: event.event_id,
        ts,
        type: 'deploy',
        title: event.title ?? null,
        version: event.version ?? null,
        severity: null,
      });
    }
  }
  return out;
}

/** The editor's form state (strings as typed). */
export interface SloForm {
  readonly name: string;
  readonly description: string;
  readonly appId: number | null;
  readonly serviceId: string | null;
  readonly sliType: SloSliType;
  readonly latencyThreshold: SloLatencyThreshold;
  readonly target: string;
  readonly windowDays: (typeof SLO_WINDOWS)[number];
  readonly teamId: string | null;
}

/** A new SLO's form (99.9% over 28 days, availability). */
export function emptyForm(appId: number | null): SloForm {
  return {
    name: '',
    description: '',
    appId,
    serviceId: null,
    sliType: 'availability',
    latencyThreshold: 'apdex_t',
    target: '99.9',
    windowDays: 28,
    teamId: null,
  };
}

/** The form of an existing SLO. */
export function formOf(slo: Slo): SloForm {
  return {
    name: slo.name,
    description: slo.description ?? '',
    appId: slo.app_id,
    serviceId: slo.service_id ?? null,
    sliType: slo.sli_type,
    latencyThreshold: slo.latency_threshold ?? 'apdex_t',
    target: String(slo.target_percent),
    windowDays: (SLO_WINDOWS as readonly number[]).includes(slo.window_days)
      ? (slo.window_days as (typeof SLO_WINDOWS)[number])
      : 28,
    teamId: slo.team_id ?? null,
  };
}

/** The first invalid field of a form, or null; the server checks again. */
export function invalidField(form: SloForm): 'name' | 'app' | 'target' | null {
  const name = form.name.trim();
  if (name === '' || Array.from(name).length > 100) {
    return 'name';
  }
  if (form.appId === null) {
    return 'app';
  }
  const target = parseTarget(form.target);
  return target === null ? 'target' : null;
}

/** A typed target: 90 to 99.99 with at most two decimals, else null. */
export function parseTarget(text: string): number | null {
  const trimmed = text.trim();
  if (!/^\d{2}(\.\d{1,2})?$/.test(trimmed)) {
    return null;
  }
  const value = Number(trimmed);
  return value >= SLO_TARGET_MIN && value <= SLO_TARGET_MAX ? value : null;
}

/** The request input of a valid form. */
export function inputOf(form: SloForm): SloInput | null {
  const target = parseTarget(form.target);
  if (invalidField(form) !== null || target === null || form.appId === null) {
    return null;
  }
  return {
    name: form.name.trim(),
    description: form.description.trim() === '' ? null : form.description,
    appId: form.appId,
    serviceId: form.serviceId,
    sliType: form.sliType,
    latencyThreshold: form.sliType === 'latency' ? form.latencyThreshold : null,
    targetPercent: target,
    windowDays: form.windowDays,
    teamId: form.teamId,
  };
}

/** The error budget in the window as allowed bad minutes of a constant failure ("43 min"). */
export function budgetMinutes(targetPercent: number, windowDays: number): number {
  return Math.round(((100 - targetPercent) / 100) * windowDays * 24 * 60);
}
