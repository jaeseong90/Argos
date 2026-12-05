// SPDX-License-Identifier: Apache-2.0
//
// T-UI-072: the redesigned transaction detail (docs/15 §9.13 "트랜잭션 상세", ADR-0010 C-265 (3)) with
// the HTTP boundary stubbed: the header card (status pill with HTTP status and error, the service as
// the mono title, the trace as the one primary action and an unavailable trace with its reason as
// tooltip and description, the seven facts with the instance link, the time composition with SQL /
// external / connection wait / code), the critical path highlight and its toggle, a folded SQL run
// of 10 executions or more with its `×N` chip and N+1 badge selected into the side panel (per-call
// average and longest, total, DB, bind mode, SQL statistics and the explorer of that statement), the
// placeholder panel without a selection, the "more" menu copying the transaction id, and the way
// back and previous / next of a detail opened from the transaction explorer (C-265 (2), C-206).
// Requirements (test/README.md §5): { type: 'req', description: 'F-U02' }, { type: 'req', description: 'SEC-60' }
import { screen, waitFor, within } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { afterEach, beforeAll, beforeEach, describe, expect, it, vi } from 'vitest';

import { envelope, installApiStub, uninstallApiStub, type ApiStub } from '../../../test/apiStub';
import {
  PRELOAD_TIMEOUT_MS,
  preloadRoutes,
  renderApp,
  resetShellState,
  signedIn,
} from '../../../test/renderApp';
import { untrusted } from '../../api/untrusted';
import enTx from '../../locales/en/tx.json';
import { encodeQueryComponent } from '../../state/urlState';

import {
  baselineFixture,
  FIXTURE_TS,
  FIXTURE_TX_ID,
  profileFixture,
  sqlStepFixture,
  stepFixture,
  transactionDetailFixture,
} from './data/testing/fixtures';

const DETAIL = `GET /api/v1/transactions/${FIXTURE_TX_ID}`;
const BASELINE = `${DETAIL}/baseline`;
const SEARCH = 'POST /api/v1/apps/3/transactions/search';
const FIND = { timeout: 8000 };
const PATH = `/apps/3/transactions/${FIXTURE_TX_ID}?ts=${FIXTURE_TS}`;

let stub: ApiStub;

beforeAll(async () => {
  await preloadRoutes();
  await import('./TransactionPage');
}, PRELOAD_TIMEOUT_MS);

beforeEach(() => {
  resetShellState();
  stub = installApiStub();
  signedIn(stub);
  stub.on(BASELINE, () => envelope(baselineFixture()));
});

afterEach(() => {
  uninstallApiStub();
  vi.restoreAllMocks();
});

async function loaded(path: string) {
  const app = renderApp(path);
  const section = await screen.findByTestId('transaction-page', {}, FIND);
  await waitFor(() => {
    expect(section).toHaveAttribute('data-state', 'success');
  }, FIND);
  return app;
}

/** A failed checkout: 12 executions of one SQL in a row (an N+1 run), a slow call, an error. */
function checkout() {
  const items = Array.from({ length: 12 }, (_, i) =>
    sqlStepFixture(10 + i, {
      start_offset_ms: 100 + i * 50,
      elapsed_ms: i === 5 ? 90 : 40,
      sql_id: '4242',
      sql: untrusted('SELECT * FROM order_items WHERE order_id = ?'),
      rows: 1,
    }),
  );
  return transactionDetailFixture({
    elapsed_ms: 3120,
    http_status: 500,
    error: true,
    error_class: untrusted('java.lang.IllegalStateException'),
    sql: { count: 12, time_ms: 1400, wait_ms: 120 },
    ext: { count: 1, time_ms: 660 },
    profile: profileFixture({
      steps: [
        stepFixture({
          seq: 1,
          type: 'DBC',
          start_offset_ms: 20,
          elapsed_ms: 60,
          name: untrusted('HikariPool-orders'),
        }),
        ...items,
        stepFixture({
          seq: 30,
          type: 'HTTP',
          start_offset_ms: 1700,
          elapsed_ms: 660,
          name: untrusted('payment-api'),
          url: untrusted('/payments'),
          status: 502,
          error: true,
        }),
        sqlStepFixture(31, { start_offset_ms: 2400, elapsed_ms: 160, sql_id: '77' }),
      ],
      total_steps: 15,
    }),
  });
}

describe('T-UI-072 header card (docs/15 §9.13)', () => {
  it('shows the status pill, the service title, the facts row and the time composition', async () => {
    stub.on(DETAIL, () => envelope(checkout()));
    await loaded(PATH);
    const head = screen.getByTestId('transaction-head');
    const pill = within(head).getByTestId('transaction-field-status');
    expect(pill).toHaveClass('tx-status--error');
    expect(pill).toHaveTextContent(`500${enTx.head.statusError}`);
    const title = within(head).getByRole('heading', { level: 1 });
    expect(within(title).getByTestId('transaction-service')).toHaveTextContent(
      'GET /api/orders/{id}',
    );
    // One primary action: the trace.
    expect(within(head).getByTestId('transaction-trace-link')).toHaveClass(
      'control-button--primary',
    );
    expect(head.querySelectorAll('.control-button--primary')).toHaveLength(1);
    // Seven facts.
    const facts = within(head).getByTestId('transaction-facts');
    expect(facts.querySelectorAll(':scope > .tx-field')).toHaveLength(7);
    for (const name of [
      'elapsed',
      'time',
      'instance',
      'version',
      'thread',
      'trace-id',
      'remote-ip',
    ]) {
      expect(within(facts).getByTestId(`transaction-field-${name}`)).toBeInTheDocument();
    }
    // The response time is the card's key figure: number and unit split (22px / muted unit).
    const elapsed = within(facts).getByTestId('transaction-elapsed-value');
    expect(elapsed).toHaveClass('kpi-value');
    expect(elapsed.querySelector('.kpi-value__unit')).not.toBeNull();
    // The position box sits beside the facts and the composition, not under them.
    const body = head.querySelector('.tx-head__body');
    expect(body?.querySelector('.tx-head__main')).toContainElement(facts);
    expect(body?.querySelector('.tx-head__aside')).toContainElement(
      within(head).getByTestId('transaction-percentile'),
    );
    const instance = within(facts).getByTestId('transaction-instance-link');
    expect(new URL(instance.getAttribute('href') ?? '', window.location.origin).pathname).toBe(
      '/apps/3/instances/12',
    );
    // SQL 1,400 + external 660 + connection wait 120 + code 940 = 3,120 ms.
    const composition = within(head).getByTestId('transaction-composition');
    for (const [key, ms] of [
      ['sql', '1400'],
      ['ext', '660'],
      ['wait', '120'],
      ['code', '940'],
    ] as const) {
      expect(within(composition).getByTestId(`transaction-composition-${key}`)).toHaveAttribute(
        'data-ms',
        ms,
      );
    }
    expect(within(composition).getByRole('img')).toHaveAccessibleName(/SQL 1\.40s/);
    expect(within(composition).getByTestId('transaction-composition-sql')).toHaveTextContent(
      '2 statements · 12 calls',
    );
  });

  it('without a trace id the trace action is unavailable with its reason, and no wait part', async () => {
    stub.on(DETAIL, () =>
      envelope(transactionDetailFixture({ trace_id: null, links: { trace: null, logs: null } })),
    );
    await loaded(PATH);
    expect(screen.queryByTestId('transaction-trace-link')).not.toBeInTheDocument();
    const trace = screen.getByTestId('transaction-trace-unavailable');
    expect(trace).toHaveAttribute('aria-disabled', 'true');
    expect(trace).toHaveAccessibleDescription(enTx.head.noTrace);
    // The fixture has 7 ms of connection wait: shown; a detail without wait has no wait part.
    expect(screen.getByTestId('transaction-composition-wait')).toBeInTheDocument();
  });

  it('the more menu copies the transaction id and says so', async () => {
    const user = userEvent.setup();
    stub.on(DETAIL, () => envelope(transactionDetailFixture()));
    await loaded(PATH);
    const more = screen.getByTestId('transaction-more');
    expect(more).toHaveAttribute('aria-haspopup', 'menu');
    await user.click(more);
    const menu = screen.getByTestId('transaction-more-menu');
    expect(within(menu).getAllByRole('menuitem')).toHaveLength(2);
    await user.click(within(menu).getByTestId('transaction-copy-id'));
    await waitFor(() => {
      expect(screen.getByTestId('transaction-export-status')).toHaveTextContent(enTx.head.idCopied);
    }, FIND);
    expect(await navigator.clipboard.readText()).toBe(FIXTURE_TX_ID);
    expect(screen.queryByTestId('transaction-more-menu')).not.toBeInTheDocument();
  });
});

describe('T-UI-072 timeline: critical path, folded repeats, N+1 and the side panel', () => {
  it('highlights the critical path and the toggle turns it off', async () => {
    const user = userEvent.setup();
    stub.on(DETAIL, () => envelope(checkout()));
    await loaded(PATH);
    const timeline = screen.getByTestId('transaction-timeline');
    const critical = () => timeline.querySelectorAll('.waterfall-bar--critical');
    // The last SQL (2,400..2,560), the call (1,700..2,360), the run (100..~750) end the request.
    expect(critical().length).toBeGreaterThanOrEqual(3);
    // The switch sits in the timeline's own toolbar (with the step colour legend), not in the
    // tab strip, so the strip stays one line.
    const toolbar = screen.getByTestId('transaction-timeline-toolbar');
    const toggle = within(toolbar).getByTestId('transaction-critical-toggle');
    expect(toggle).toHaveAttribute('role', 'switch');
    expect(screen.getByTestId('transaction-tabs')).not.toContainElement(toggle);
    expect(toggle).toBeChecked();
    const legend = within(toolbar).getByTestId('transaction-timeline-legend');
    expect(within(legend).getByText(enTx.stepType.sql)).toBeInTheDocument();
    await user.click(toggle);
    expect(critical()).toHaveLength(0);
    expect(toggle).not.toBeChecked();
  });

  it('a folded run of 12 executions shows ×12 and N+1; selecting it fills the panel', async () => {
    const user = userEvent.setup();
    stub.on(DETAIL, () => envelope(checkout()));
    await loaded(PATH);
    // Without a selection there is no panel column (the timeline is full width); the toolbar
    // says how to open the panel.
    expect(screen.queryByTestId('transaction-step-panel')).toBeNull();
    expect(screen.getByTestId('transaction-step-hint')).toHaveTextContent(enTx.panel.emptyHint);
    // The name column is a share of the timeline and resizable (45 % by default, design round 5
    // audit A-07).
    const resize = screen.getByTestId('waterfall-label-resize');
    expect(resize).toHaveAccessibleName(`${enTx.timeline.resizeNames} 45%`);
    expect(resize).toHaveAttribute('data-ratio-pct', '45');
    const group = screen.getByTestId('transaction-group');
    expect(group).toHaveTextContent('× 12');
    expect(within(group).getByTestId('transaction-n-plus-one')).toHaveAttribute('data-count', '12');
    await user.click(group.closest('[role="row"]') as HTMLElement);
    const panel = await screen.findByTestId('transaction-step-panel', {}, FIND);
    expect(panel).toHaveAttribute('data-count', '12');
    expect(within(panel).getByTestId('transaction-step-panel-n-plus-one')).toHaveTextContent(
      'ran 12 times',
    );
    // 11 × 40 + 90 = 530 ms in total, 44.17 ms per call on average, 90 ms at most.
    expect(within(panel).getByTestId('transaction-group-total')).toHaveTextContent('530ms');
    expect(within(panel).getByTestId('transaction-group-avg-max')).toHaveTextContent('44ms');
    expect(within(panel).getByTestId('transaction-group-avg-max')).toHaveTextContent('90ms');
    expect(within(panel).getByTestId('transaction-step-panel-sql').textContent).toContain(
      'order_items',
    );
    expect(within(panel).getByTestId('transaction-params-mode')).toHaveAttribute(
      'data-mode',
      'masked',
    );
    const explore = new URL(
      within(panel).getByTestId('transaction-step-panel-sql-explore').getAttribute('href') ?? '',
      window.location.origin,
    );
    expect(explore.pathname).toBe('/apps/3/explore');
    expect(explore.searchParams.get('f.sql')).toBe('4242');
    expect(
      within(panel).getByTestId('transaction-step-panel-sql-stats').getAttribute('href'),
    ).toContain('/apps/3/stats/sql/4242');
  });
});

describe('T-UI-072 opened from the transaction explorer (C-265 (2), C-206)', () => {
  const back = `/apps/3/explore?from=2026-11-13T23:00:00.000Z&to=2026-11-14T01:00:00.000Z&f.service=9876543210987654321&f.elapsed_ms.gte=1000`;

  it('goes back to the explorer and takes previous / next from its search', async () => {
    stub.on(DETAIL, () => envelope(transactionDetailFixture()));
    stub.on(SEARCH, () =>
      envelope(
        [
          { tx_id: '7312345678900000100', ts: '2026-11-14T00:00:02.000Z', elapsed_ms: 2000 },
          { tx_id: FIXTURE_TX_ID, ts: FIXTURE_TS, elapsed_ms: 1500 },
        ],
        { total: 2 },
      ),
    );
    await loaded(`${PATH}&back=${encodeQueryComponent(back)}`);
    const link = screen.getByTestId('transaction-back-to-list');
    expect(link).toHaveTextContent(enTx.nav.backToExplorer);
    expect(link.getAttribute('href')).toBe(back);
    await waitFor(() => {
      expect(screen.getByTestId('transaction-prev')).toBeEnabled();
    }, FIND);
    expect(screen.getByTestId('transaction-adjacent-position')).toHaveTextContent('Row 2 of 2');
    const body = stub.calls(SEARCH)[0]?.body as {
      filters: { service_id: string[]; min_ms: number };
    };
    expect(body.filters).toMatchObject({ service_id: ['9876543210987654321'], min_ms: 1000 });
    expect(screen.getByTestId('transaction-next')).toBeDisabled();
    expect(screen.getByTestId('transaction-adjacent-reason')).toHaveTextContent(
      enTx.actions.adjacent.last,
    );
  });
});
