// SPDX-License-Identifier: Apache-2.0
//
// T-UI-071: the transaction explorer screen `/apps/:appId/explore` (docs/15 §9.13, ADR-0010 C-265
// (2)) with the HTTP boundary stubbed: it loads as a screen (not the placeholder), asks the search
// and the summary the URL's question (the selection's bounds, the conditions, the summary without
// the facet's own field), shows the condition chips with names, the facets with counts, the summary
// figures (count, exact p95 from the slowest rows or the dash, errors from the summary), the list
// with a composition bar per row, opens a row as the detail with `ts` and `back` and remembers the
// order for previous / next, groups by instance, adds a condition from a facet and from the form,
// exports CSV through the server, refuses a range over 24 hours with shorter ones offered, saves a
// view in this browser without user conditions, and renders collected names as text (T-UI-005).
// Requirements (test/README.md §5): { type: 'req', description: 'F-U02' }, { type: 'req', description: 'SEC-60' }, { type: 'req', description: 'SEC-40' }
import { screen, waitFor, within } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { afterEach, beforeAll, beforeEach, describe, expect, it } from 'vitest';

import { envelope, installApiStub, uninstallApiStub, type ApiStub } from '../../../test/apiStub';
import {
  PRELOAD_TIMEOUT_MS,
  preloadRoutes,
  renderApp,
  resetShellState,
  signedIn,
} from '../../../test/renderApp';
import { findInjectedMarkup, XSS_PAYLOADS } from '../../components/testing/xssPayloads';
import enExplore from '../../locales/en/explore.json';
import { clearListContexts, listNeighbours } from '../xlog/list/listContext';

const SEARCH = 'POST /api/v1/apps/3/transactions/search';
const SUMMARY = 'POST /api/v1/apps/3/xlog/summary';
const FIND = { timeout: 8000 };
const FROM = '2026-11-14T00:00:00.000Z';
const TO = '2026-11-14T01:00:00.000Z';
const BASE = `/apps/3/explore?from=${FROM}&to=${TO}`;

let stub: ApiStub;

beforeAll(async () => {
  await preloadRoutes();
  await import('./ExplorePage');
}, PRELOAD_TIMEOUT_MS);

beforeEach(() => {
  resetShellState();
  clearListContexts();
  stub = installApiStub();
  signedIn(stub);
});

afterEach(() => {
  uninstallApiStub();
});

function row(i: number, partial: Record<string, unknown> = {}) {
  return {
    tx_id: `73120000000000${String(1000 + i)}`,
    ts: new Date(Date.parse(FROM) + i * 1000).toISOString(),
    service: 'POST /api/orders/{id}/checkout',
    service_id: '17',
    elapsed_ms: 5000 - i * 100,
    http_status: i % 3 === 0 ? 500 : 200,
    error: i % 3 === 0,
    error_class: i % 3 === 0 ? 'IllegalStateException' : null,
    error_class_id: i % 3 === 0 ? '901' : null,
    instance: `order-${String(i % 2)}`,
    instance_id: 10 + (i % 2),
    sql_count: 4,
    sql_time_ms: 1000,
    ext_count: 1,
    ext_time_ms: 2000,
    user_id: null,
    user_id_mode: 'off',
    has_profile: true,
    kind: 'HTTP',
    version: '1.4.2',
    version_id: '33',
    ...partial,
  };
}

const ROWS = Array.from({ length: 6 }, (_, i) => row(i));

function summary(count = 6) {
  return {
    count,
    by_service: [
      {
        service_id: '17',
        name: 'POST /api/orders/{id}/checkout',
        count,
        avg_ms: 4750,
        max_ms: 5000,
        errors: 2,
      },
    ],
    by_instance: [
      { instance_id: 10, name: 'order-0', count: 3, avg_ms: 4800, max_ms: 5000, errors: 2 },
      { instance_id: 11, name: 'order-1', count: 3, avg_ms: 4700, max_ms: 4900, errors: 0 },
    ],
    by_status: [
      { http_status: 200, count: 4, errors: 0 },
      { http_status: 500, count: 2, errors: 2 },
    ],
    by_error_class: [{ error_class_id: '901', name: 'IllegalStateException', count: 2 }],
    // Server percentiles (ADR-0010 C-270), unlike the rows' own on purpose: a complete list wins.
    p50_ms: 4100,
    p95_ms: 4950,
    percentiles_estimated: false,
  };
}

function answer(rows = ROWS, total = rows.length) {
  stub.on(SEARCH, () => envelope(rows, { total, next_cursor: null }));
  stub.on(SUMMARY, () => envelope(summary(total)));
}

async function opened(path: string) {
  const app = renderApp(path);
  const page = await screen.findByTestId('explore-page', {}, FIND);
  return { app, page };
}

async function listed() {
  await waitFor(() => {
    expect(screen.getByTestId('explore-list')).toHaveAttribute('data-state', 'ready');
  }, FIND);
}

describe('T-UI-071 transaction explorer (docs/15 §9.13)', () => {
  it('loads the screen and asks the search and the summary the URL question', async () => {
    answer();
    const sel = 'ms:1000-9000,ts:1763078400000-1763078500000';
    await opened(`${BASE}&f.service=17&f.instance=10&sel=${sel}`);
    await listed();
    expect(screen.queryByTestId('route-pending')).not.toBeInTheDocument();
    const search = stub.calls(SEARCH)[0]?.body as {
      from: string;
      to: string;
      filters: Record<string, unknown>;
      sort: string;
    };
    expect(search.from).toBe(new Date(1763078400000).toISOString());
    expect(search.to).toBe(new Date(1763078500001).toISOString());
    expect(search.filters).toMatchObject({
      service_id: ['17'],
      instance_id: [10],
      min_ms: 1000,
      max_ms: 9000,
    });
    expect(search.sort).toBe('elapsed_ms:desc');
    // The summary of the conditions, and the facets' summaries without their own field.
    const bodies = stub.calls(SUMMARY).map((call) => call.body as Record<string, unknown>);
    expect(bodies).toContainEqual(expect.objectContaining({ service: ['17'], instance: [10] }));
    expect(bodies.some((b) => b.service === undefined && Array.isArray(b.instance))).toBe(true);
    expect(bodies.some((b) => b.instance === undefined && Array.isArray(b.service))).toBe(true);
    expect(screen.getByTestId('explore-origin')).toHaveTextContent(
      enExplore.page.fromSelection.replace('$t(common:term.xlog)', 'XLog'),
    );
    // Chips: the selection and named conditions; the shell's own chip bar is hidden by CSS.
    const conditions = screen.getByTestId('explore-conditions');
    expect(within(conditions).getByTestId('explore-selection-chip')).toBeInTheDocument();
    const chips = within(conditions).getAllByTestId('filter-chip');
    expect(chips.map((c) => c.getAttribute('data-field'))).toEqual(['service', 'instance']);
    await waitFor(() => {
      expect(chips[1]).toHaveTextContent('order-0');
    }, FIND);
  });

  it('more matches than the rows reach: p50 and p95 come from the summary (C-270)', async () => {
    answer(ROWS, 50_000);
    await opened(BASE);
    await listed();
    const summaryCard = await screen.findByTestId('explore-summary', {}, FIND);
    await waitFor(() => {
      expect(within(summaryCard).getByTestId('explore-summary-p50')).toHaveAttribute(
        'data-value',
        '4100',
      );
    }, FIND);
    expect(within(summaryCard).getByTestId('explore-summary-p95')).toHaveAttribute(
      'data-value',
      '4950',
    );
    expect(within(summaryCard).queryByTestId('explore-summary-p50-estimated')).toBeNull();
  });

  it('shows the summary figures, the facets and a composition bar per row', async () => {
    answer();
    await opened(BASE);
    await listed();
    const summaryCard = await screen.findByTestId('explore-summary', {}, FIND);
    expect(within(summaryCard).getByTestId('explore-summary-count')).toHaveAttribute(
      'data-value',
      '6',
    );
    // Complete list: nearest-rank p50 of 4,500..5,000 = the 3rd smallest = 4,700.
    expect(within(summaryCard).getByTestId('explore-summary-p50')).toHaveAttribute(
      'data-value',
      '4700',
    );
    expect(within(summaryCard).getByTestId('explore-summary-p95')).toHaveAttribute(
      'data-value',
      '5000',
    );
    await waitFor(() => {
      expect(within(summaryCard).getByTestId('explore-summary-errors')).toHaveAttribute(
        'data-value',
        '2',
      );
    }, FIND);
    const facets = screen.getByTestId('explore-facets');
    await waitFor(() => {
      expect(facets).toHaveAttribute('data-state', 'ready');
    }, FIND);
    const instanceRows = within(
      within(facets).getByTestId('explore-facet-instance'),
    ).getAllByTestId('explore-facet-row');
    expect(
      instanceRows.map((r) => [r.getAttribute('data-value'), r.getAttribute('data-count')]),
    ).toEqual([
      ['10', '3'],
      ['11', '3'],
    ]);
    // HTTP status values are shown as their codes (no collected name, never the dash).
    const httpRows = within(within(facets).getByTestId('explore-facet-http')).getAllByTestId(
      'explore-facet-row',
    );
    expect(httpRows.map((r) => r.querySelector('.explore-facet__name')?.textContent)).toEqual([
      '200',
      '500',
    ]);
    const bars = screen.getAllByTestId('explore-row-composition');
    expect(bars).toHaveLength(6);
    const first = bars[0] as HTMLElement;
    // 5,000 ms: SQL 1,000, external 2,000, code 2,000.
    expect(
      [...first.querySelectorAll('[data-part]')].map((p) => [
        p.getAttribute('data-part'),
        p.getAttribute('data-ms'),
      ]),
    ).toEqual([
      ['sql', '1000'],
      ['ext', '2000'],
      ['rest', '2000'],
    ]);
  });

  it('p95 is the dash with its reason when neither the rows nor a summary of the same transactions give it', async () => {
    // The slowest rows do not reach the rank, and the summary counted other transactions (a
    // condition it cannot apply): its percentiles do not describe these matches.
    stub.on(SEARCH, () => envelope(ROWS, { total: 50_000, next_cursor: null }));
    stub.on(SUMMARY, () => envelope(summary(49_000)));
    await opened(BASE);
    await listed();
    const p95 = screen.getByTestId('explore-summary-p95');
    expect(p95).toHaveAttribute('data-value', '');
    expect(p95).toHaveTextContent('—');
    expect(p95).toHaveAttribute('title', enExplore.summary.percentileUnknown);
    // The routine "first 1,000 rows" limit is an info icon next to the muted count, not a box.
    const truncated = screen.getByTestId('explore-list-truncated');
    expect(within(truncated).getByRole('button')).toHaveAccessibleName(
      enExplore.list.truncatedLabel,
    );
    expect(screen.getByTestId('explore-list-count')).toHaveAttribute('data-total', '50000');
  });

  it('a facet value adds its condition; the form adds a response time range', async () => {
    const user = userEvent.setup();
    answer();
    const { app } = await opened(BASE);
    await listed();
    const facets = screen.getByTestId('explore-facets');
    await waitFor(() => {
      expect(facets).toHaveAttribute('data-state', 'ready');
    }, FIND);
    const order1 = within(within(facets).getByTestId('explore-facet-instance'))
      .getAllByTestId('explore-facet-row')
      .find((r) => r.getAttribute('data-value') === '11') as HTMLElement;
    // The share is a bar behind the value (grey until checked), not an underline.
    const share = order1.querySelector('.explore-facet__share');
    expect(share).toHaveAttribute('data-tone', 'default');
    expect(order1.querySelector<HTMLElement>('.explore-facet__fill')?.style.width).toBe('50%');
    await user.click(within(order1).getByRole('checkbox'));
    await waitFor(() => {
      expect(new URLSearchParams(app.url().split('?')[1]).getAll('f.instance')).toEqual(['11']);
    }, FIND);
    await user.click(screen.getByTestId('explore-add-condition'));
    await user.selectOptions(screen.getByTestId('explore-add-field'), 'elapsed_ms');
    await user.type(screen.getByTestId('explore-add-min'), '1000');
    await user.click(screen.getByTestId('explore-add-submit'));
    await waitFor(() => {
      expect(new URLSearchParams(app.url().split('?')[1]).get('f.elapsed_ms.gte')).toBe('1000');
    }, FIND);
    // A bad range is refused with the reason, nothing written.
    await user.click(screen.getByTestId('explore-add-condition'));
    await user.selectOptions(screen.getByTestId('explore-add-field'), 'elapsed_ms');
    await user.type(screen.getByTestId('explore-add-min'), '5000');
    await user.type(screen.getByTestId('explore-add-max'), '10');
    await user.click(screen.getByTestId('explore-add-submit'));
    expect(screen.getByTestId('explore-add-problem')).toHaveTextContent(
      enExplore.conditions.editor.invalidRange,
    );
  });

  it('opens a row as the detail with back and remembers the shown order (grouped by instance)', async () => {
    const user = userEvent.setup();
    answer();
    const { app } = await opened(BASE);
    await listed();
    await user.click(screen.getByTestId('explore-group-instance'));
    const groups = screen.getAllByTestId('explore-group');
    expect(groups.map((g) => g.getAttribute('data-key'))).toEqual(['i10', 'i11']);
    const back = app.url();
    const rows = within(screen.getByTestId('explore-list')).getAllByRole('row').slice(1);
    // Grouped order: order-0 rows (0, 2, 4) then order-1 rows (1, 3, 5).
    await user.click(rows[1] as HTMLElement);
    await waitFor(() => {
      expect(app.url().startsWith(`/apps/3/transactions/${row(2).tx_id}?`)).toBe(true);
    }, FIND);
    const params = new URLSearchParams(app.url().split('?')[1]);
    expect(params.get('back')).toBe(back);
    expect(params.get('ts')).toBe(row(2).ts);
    const neighbours = listNeighbours(back, row(2).tx_id);
    expect(neighbours?.previous?.txId).toBe(row(0).tx_id);
    expect(neighbours?.next?.txId).toBe(row(4).tx_id);
  });

  it('exports CSV through the server search', async () => {
    const user = userEvent.setup();
    answer();
    stub.on(SEARCH, (request) => {
      const body = request.body as { limit?: number };
      return body.limit === undefined
        ? new Response('tx_id\n1\n', {
            status: 200,
            headers: {
              'Content-Type': 'text/csv',
              'Content-Disposition': 'attachment; filename="transactions.csv"',
            },
          })
        : envelope(ROWS, { total: 6 });
    });
    Object.assign(URL, { createObjectURL: () => 'blob:test', revokeObjectURL: () => undefined });
    await opened(BASE);
    await listed();
    await user.click(screen.getByTestId('csv-export'));
    await waitFor(() => {
      expect(
        stub.calls(SEARCH).some((c) => (c.body as { limit?: number }).limit === undefined),
      ).toBe(true);
    }, FIND);
  });

  it('a range over 24 hours is not searched; shorter ranges are offered', async () => {
    answer();
    await opened('/apps/3/explore?from=now-7d');
    expect(await screen.findByTestId('explore-range-limit', {}, FIND)).toHaveTextContent(
      enExplore.page.rangeLimit.title,
    );
    expect(screen.getByTestId('explore-range-last1h')).toBeInTheDocument();
    expect(stub.calls(SEARCH)).toHaveLength(0);
    expect(stub.calls(SUMMARY)).toHaveLength(0);
  });

  it('saves a view in this browser without user conditions and lists it', async () => {
    const user = userEvent.setup();
    answer();
    await opened(`${BASE}&f.service=17&f.user=alice`);
    await listed();
    await user.click(screen.getByTestId('explore-views-open'));
    await user.type(screen.getByTestId('explore-views-name'), 'Slow checkout');
    await user.click(screen.getByTestId('explore-views-save'));
    expect(screen.getByTestId('explore-views-status')).toHaveTextContent('Slow checkout');
    expect(screen.getByTestId('explore-views-status')).toHaveTextContent(enExplore.views.dropped);
    const stored = localStorage.getItem('argos.ui.exploreViews') ?? '';
    expect(stored).toContain('f.service=17');
    expect(stored).not.toContain('alice');
    expect(
      within(screen.getByTestId('explore-views-list')).getAllByTestId('explore-view'),
    ).toHaveLength(1);
  });

  it.each(XSS_PAYLOADS)('T-UI-005 renders the payload %j in names as text', async (payload) => {
    stub.on(SEARCH, () =>
      envelope([row(0, { service: payload, instance: payload, error_class: payload })], {
        total: 1,
      }),
    );
    stub.on(SUMMARY, () =>
      envelope({
        ...summary(1),
        by_service: [
          { service_id: '17', name: payload, count: 1, avg_ms: 1, max_ms: 1, errors: 1 },
        ],
        by_instance: [
          { instance_id: 10, name: payload, count: 1, avg_ms: 1, max_ms: 1, errors: 1 },
        ],
        by_error_class: [{ error_class_id: '901', name: payload, count: 1 }],
      }),
    );
    const { page } = await opened(`${BASE}&f.service=17`);
    await listed();
    await waitFor(() => {
      expect(screen.getByTestId('explore-facets')).toHaveAttribute('data-state', 'ready');
    }, FIND);
    expect(findInjectedMarkup(page)).toEqual([]);
    expect((window as { __xss?: unknown }).__xss).toBeUndefined();
    expect(page.textContent).toContain(payload);
  });
});

describe('explorer layout (ADR-0010 C-271)', () => {
  it('fits the list to the window so the page does not scroll as well as the list', async () => {
    const { listHeightFor } = await import('./ExplorePage');
    expect(listHeightFor(768)).toBe(348);
    expect(listHeightFor(1080)).toBe(660);
    expect(listHeightFor(500)).toBe(280);
    expect(listHeightFor(4000)).toBe(1200);
  });
});
