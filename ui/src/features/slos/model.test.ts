// SPDX-License-Identifier: Apache-2.0
//
// T-UI-120: the pure helpers of the SLO screens (ADR-0010 C-285 (9)): status counts and tones,
// SLI, target, budget and burn-rate formatting (no data stays empty, never 100%), the burn level
// against the alert thresholds, the editor's checks and the chart series.
// Requirements (test/README.md §5): { type: 'req', description: 'C-285' }
import { describe, expect, it } from 'vitest';

import type { Slo, SloSeries } from '../../api/slos';

import {
  budgetMinutes,
  burnLevel,
  burnRates,
  chartData,
  countByState,
  emptyForm,
  formatBudget,
  formatBurn,
  formatSli,
  formatTarget,
  formOf,
  inputOf,
  invalidField,
  parseTarget,
  stateTone,
} from './model';
import { seriesBody, sloBody, statusBody } from './testing/fixtures';

export const REQ = { type: 'req', description: 'C-285' };

describe('T-UI-120 SLO model', () => {
  it('counts SLOs by state, every state present', () => {
    const slos = [
      sloBody({ status: statusBody({ state: 'exhausted' }) }),
      sloBody({ status: statusBody({ state: 'exhausted' }) }),
      sloBody({ status: statusBody({ state: 'healthy' }) }),
    ] as unknown as Slo[];
    expect(countByState(slos)).toEqual({ exhausted: 2, at_risk: 0, healthy: 1, no_data: 0 });
    expect(stateTone('exhausted')).toBe('critical');
    expect(stateTone('no_data')).toBe('muted');
  });

  it('formats SLI with three decimals above 99.9%, budgets that can be negative, burn rates as multiples; null stays null', () => {
    expect(formatSli(0.99953, 'en')).toBe('99.953%');
    expect(formatSli(0.95, 'en')).toBe('95.00%');
    expect(formatSli(1, 'en')).toBe('100.00%');
    expect(formatSli(null, 'en')).toBeNull();
    expect(formatTarget(99.9, 'en')).toBe('99.9%');
    expect(formatBudget(-0.5, 'en')).toBe('-50%');
    expect(formatBudget(0.257, 'en')).toBe('25.7%');
    expect(formatBudget(undefined, 'en')).toBeNull();
    expect(formatBurn(14.4, 'en')).toBe('×14.4');
    expect(formatBurn(1000, 'en')).toBe('×1,000');
    expect(formatBurn(0.35, 'en')).toBe('×0.35');
    expect(formatBurn(null, 'en')).toBeNull();
  });

  it('rates the burn against the fast (14.4) and slow (6) thresholds', () => {
    expect(burnLevel(14.4)).toBe('fast');
    expect(burnLevel(6)).toBe('slow');
    expect(burnLevel(1.01)).toBe('over');
    expect(burnLevel(1)).toBe('ok');
    expect(burnLevel(null)).toBeNull();
    const rates = burnRates(sloBody() as unknown as Slo);
    expect(rates.map((r) => r.window)).toEqual(['5m', '30m', '1h', '6h', '24h']);
    expect(rates[2]?.rate).toBe(15.2);
  });

  it('checks the editor: name, application and a target of 90 to 99.99 with two decimals', () => {
    expect(parseTarget('99.9')).toBe(99.9);
    expect(parseTarget('99.99')).toBe(99.99);
    expect(parseTarget('90')).toBe(90);
    expect(parseTarget('89.99')).toBeNull();
    expect(parseTarget('99.999')).toBeNull();
    expect(parseTarget('100')).toBeNull();
    expect(parseTarget('abc')).toBeNull();
    const form = emptyForm(null);
    expect(invalidField(form)).toBe('name');
    expect(invalidField({ ...form, name: 'Checkout' })).toBe('app');
    expect(invalidField({ ...form, name: 'Checkout', appId: 3, target: '101' })).toBe('target');
    const input = inputOf({
      ...form,
      name: '  Checkout  ',
      appId: 3,
      sliType: 'latency',
      latencyThreshold: 'apdex_4t',
      target: '99.5',
      windowDays: 7,
    });
    expect(input).toEqual({
      name: 'Checkout',
      description: null,
      appId: 3,
      serviceId: null,
      sliType: 'latency',
      latencyThreshold: 'apdex_4t',
      targetPercent: 99.5,
      windowDays: 7,
      teamId: null,
    });
    expect(
      inputOf({ ...form, name: 'x', appId: 3, latencyThreshold: 'apdex_4t' })?.latencyThreshold,
    ).toBeNull();
    const edited = formOf(sloBody({ latency_threshold: null }) as unknown as Slo);
    expect(edited.serviceId).toBe('18446744073709551615');
    expect(edited.target).toBe('99.9');
  });

  it('builds the chart series of the hourly points and the budget in minutes', () => {
    const data = chartData(seriesBody() as unknown as SloSeries, 99.9);
    expect(data.ts).toHaveLength(24);
    expect(data.target.every((v) => Math.abs(v - 0.999) < 1e-12)).toBe(true);
    expect(data.sli[23]).toBeCloseTo(0.998);
    expect(data.budget[23]).toBeCloseTo(1 - 8 / 24);
    expect(budgetMinutes(99.9, 30)).toBe(43);
    expect(budgetMinutes(99, 7)).toBe(101);
  });
});
