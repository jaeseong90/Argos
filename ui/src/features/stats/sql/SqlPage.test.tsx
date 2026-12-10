// SPDX-License-Identifier: Apache-2.0
//
// The SQL list in the whole app (05 §2.5-1/-3, WO-36): the request (compare_prev, Top N, the sort
// only when the list accepts it), bucket-estimated percentiles with the estimated badge (C-14),
// null p95 apart from 0 (T-UI-007), a JDBC target include as the server's db_id (no scope note)
// and a statement include on the client (scope note, XLog f.sql), unique row keys for a statement
// on two targets, the server CSV with db_id (T-UI-004) and statements and targets as text
// (T-UI-005).
import { act, screen, waitFor, within } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { afterEach, beforeAll, beforeEach, describe, expect, it, vi } from 'vitest';

import {
  envelope,
  errorBody,
  installApiStub,
  uninstallApiStub,
  type ApiStub,
} from '../../../../test/apiStub';
import type { FakeSocket, FakeSockets } from '../../../../test/fakeWebSocket';
import {
  PRELOAD_TIMEOUT_MS,
  preloadRoutes,
  renderApp,
  resetShellState,
  signedIn,
} from '../../../../test/renderApp';
import { untrusted } from '../../../api/untrusted';
import { safeTextsWith } from '../../../components/testing/dom';
import {
  findInjectedMarkup,
  XSS_PAYLOADS,
  xssFired,
} from '../../../components/testing/xssPayloads';
import { CommonQ, parseUrl, StatsListQ, XLogQ } from '../../../state/urlState';
import { shortJdbcUrl } from '../../../utils/dbTarget';
import { activeInstance, activeItem, activeSnapshot } from '../../active/testing/fixtures';
import { FROM_ISO, RANGE_QUERY, sqlRow, sqlRows, TO_ISO } from '../testing/fixtures';

/** Requirements of every titled test in this file (test/README.md §5). */
export const REQ = { type: 'req', description: 'F-U06' };
export const REQ_TABLE = { type: 'req', description: 'F-U16' };
export const REQ_XSS = { type: 'req', description: 'SEC-61' };

const FIND = { timeout: 5000 };
const LIST = 'GET /api/v1/apps/1/sql/stats';
const ACTIVE = 'GET /api/v1/apps/1/active';

let stub: ApiStub;
let sockets: FakeSockets;

function jsonCalls() {
  return stub.calls(LIST).filter((call) => call.query.get('format') !== 'csv');
}

function lastQuery(): Record<string, string> {
  return Object.fromEntries(jsonCalls().at(-1)?.query.entries() ?? []);
}

async function open(query: string) {
  signedIn(stub);
  const app = renderApp(`/apps/1/stats/sql?${query}`);
  const page = await screen.findByTestId('stats-sql', {}, FIND);
  await waitFor(() => {
    expect(page).toHaveAttribute('data-state', 'ready');
  }, FIND);
  return app;
}

function table(): HTMLElement {
  const element = document.querySelector<HTMLElement>('[data-table-id="stats-sql"]');
  if (element === null) {
    throw new Error('SQL table not rendered');
  }
  return element;
}

function rowKeys(): (string | null)[] {
  return within(table())
    .getAllByTestId('data-table-row')
    .map((row) => row.getAttribute('data-row-key'));
}

function cell(rowKey: string, column: string): HTMLElement {
  const element = table().querySelector<HTMLElement>(
    `[data-row-key="${rowKey}"] [data-column="${column}"]`,
  );
  if (element === null) {
    throw new Error(`no cell ${rowKey}/${column}`);
  }
  return element;
}

beforeAll(preloadRoutes, PRELOAD_TIMEOUT_MS);

beforeEach(() => {
  sockets = resetShellState();
  stub = installApiStub();
});

afterEach(() => {
  uninstallApiStub();
  vi.restoreAllMocks();
  Reflect.deleteProperty(window, '__xss');
});

describe('SQL list (docs/14 §4.8, 05 §2.5-1)', () => {
  it('T-UI-004 asks with compare_prev and Top N and keeps the server order', async () => {
    stub.on(LIST, () => envelope(sqlRows()));
    await open(`${RANGE_QUERY}&kind=ALL&limit=10`);
    expect(lastQuery()).toEqual({
      from: FROM_ISO,
      to: TO_ISO,
      kind: 'ALL',
      limit: '10',
      compare_prev: 'true',
    });
    expect(rowKeys()).toEqual(['21', '22']);
    // The data source name, never the JDBC URL (the URL is in the tooltip).
    expect(cell('21', 'db')).toHaveTextContent(/^shop$/);
    expect(within(cell('21', 'count')).getByTestId('stats-delta-count')).toHaveAttribute(
      'data-value',
      '0.2',
    );
    // The errors column is a count: no error-rate change in points next to it (ADR-0010 C-271).
    expect(within(cell('21', 'errors')).queryByTestId('stats-delta-error_rate')).toBeNull();
  });

  it('C-14 marks the bucket percentiles as estimated; T-UI-007 null p95 is the dash', async () => {
    stub.on(LIST, () => envelope(sqlRows()));
    await open(RANGE_QUERY);
    const header = table().querySelector('th[data-column="p95_ms"]');
    expect(within(header as HTMLElement).getByTestId('estimated-badge')).toBeInTheDocument();
    expect(
      table().querySelector('th[data-column="count"] [data-testid="estimated-badge"]'),
    ).toBeNull();
    const missing = within(cell('22', 'p95_ms')).getByTestId('stats-value');
    expect(missing).toHaveAttribute('data-missing', 'true');
    expect(missing).toHaveTextContent('—');
    expect(within(cell('21', 'p95_ms')).getByTestId('stats-value')).toHaveAttribute(
      'data-value',
      '18',
    );
  });

  it('C-14 shows no estimated badge when the server says the values are exact', async () => {
    stub.on(LIST, () => envelope(sqlRows().map((row) => ({ ...row, estimated: false }))));
    await open(RANGE_QUERY);
    expect(screen.queryByTestId('estimated-badge')).toBeNull();
  });

  it('T-UI-004 the sort switch asks p95 and errors as API sorts', async () => {
    stub.on(LIST, () => envelope(sqlRows()));
    const user = userEvent.setup();
    await open(RANGE_QUERY);
    await user.click(screen.getByTestId('stats-sort-p95_ms'));
    await waitFor(() => {
      expect(lastQuery().sort).toBe('p95_ms:desc');
    }, FIND);
    await user.click(screen.getByTestId('stats-sort-errors'));
    await waitFor(() => {
      expect(lastQuery().sort).toBe('errors:desc');
    }, FIND);
    expect(screen.getByTestId('stats-sort-errors')).toHaveAttribute('aria-pressed', 'true');
  });

  it('T-UI-004 a target include asks the server for that db_id and needs no scope note', async () => {
    stub.on(LIST, (request) =>
      envelope(request.query.get('db_id') === '32' ? [sqlRows()[1]] : sqlRows()),
    );
    const user = userEvent.setup();
    const app = await open(RANGE_QUERY);
    await user.click(within(cell('22', 'db')).getByTestId('cell-filter-include'));
    await waitFor(() => {
      expect(lastQuery().db_id).toBe('32');
    }, FIND);
    expect(parseUrl(StatsListQ, app.router.state.location.search).state.filters).toEqual([
      { field: 'db', op: 'eq', value: '32' },
    ]);
    await waitFor(() => {
      expect(rowKeys()).toEqual(['22']);
    }, FIND);
    expect(screen.queryByTestId('stats-filter-scope')).toBeNull();
    const chip = await screen.findByTestId('filter-chip', {}, FIND);
    // The chip names the target by its data source name, as the table does.
    expect(chip).toHaveTextContent('stock');
    expect(chip).not.toHaveTextContent('jdbc:');
  });

  it('T-UI-004 a statement include narrows on the client and goes to the XLog as f.sql', async () => {
    stub.on(LIST, () => envelope(sqlRows()));
    const user = userEvent.setup();
    await open(RANGE_QUERY);
    const before = jsonCalls().length;
    await user.click(within(cell('21', 'sql')).getByTestId('cell-filter-include'));
    await waitFor(() => {
      expect(rowKeys()).toEqual(['21']);
    }, FIND);
    expect(jsonCalls()).toHaveLength(before);
    expect(screen.getByTestId('stats-filter-scope')).toBeInTheDocument();
    const href = screen.getByTestId('stats-open-xlog').getAttribute('href') ?? '';
    expect(parseUrl(XLogQ, href.split('?')[1] ?? '').state.filters).toEqual([
      { field: 'sql', op: 'eq', value: '21' },
    ]);
  });

  it('keeps row keys unique for a statement that runs on two targets', async () => {
    stub.on(LIST, () =>
      envelope([
        sqlRow(),
        sqlRow({
          db: { ...sqlRow().db, db_id: '32', target: untrusted('jdbc:postgresql://replica/shop') },
        }),
      ]),
    );
    await open(RANGE_QUERY);
    expect(rowKeys()).toEqual(['21:31', '21:32']);
    const row = table().querySelector('[data-row-key="21:32"]');
    expect(row).toHaveAttribute('data-sql-id', '21');
    expect(row).toHaveAttribute('data-db-id', '32');
  });

  it('T-UI-004 exports CSV through the server with db_id and the list parameters', async () => {
    stub.on(LIST, (request) =>
      request.query.get('format') === 'csv' ? envelope([]) : envelope(sqlRows()),
    );
    const user = userEvent.setup();
    await open(`${RANGE_QUERY}&f.db=31&sort=count:desc`);
    await user.click(screen.getByTestId('csv-export'));
    await screen.findByTestId('stats-csv-error', {}, FIND);
    const csv = stub.calls(LIST).filter((call) => call.query.get('format') === 'csv');
    expect(csv).toHaveLength(1);
    const { format, tz, ...rest } = Object.fromEntries(csv[0]?.query.entries() ?? []);
    expect(format).toBe('csv');
    expect(tz).not.toBe('');
    expect(rest).toEqual(lastQuery());
    expect(rest.db_id).toBe('31');
    expect(rest.sort).toBe('count:desc');
  });

  it('T-UI-005 renders XSS payloads in statements and targets as text', async () => {
    stub.on(LIST, () =>
      envelope(
        XSS_PAYLOADS.map((payload, index) =>
          sqlRow({
            sql_id: String(100 + index),
            sql_normalized: untrusted(payload),
            db: {
              ...sqlRow().db,
              db_id: String(200 + index),
              name: null,
              target: untrusted(payload),
            },
          }),
        ),
      ),
    );
    await open(`${RANGE_QUERY}&limit=50`);
    for (const [index, payload] of XSS_PAYLOADS.entries()) {
      // The statement with its full text as the title; the target's short name as text.
      expect(safeTextsWith(table(), payload).length).toBeGreaterThanOrEqual(1);
      expect(cell(String(100 + index), 'db').textContent).toBe(shortJdbcUrl(payload));
    }
    expect(findInjectedMarkup(screen.getByTestId('stats-sql'))).toEqual([]);
    expect(xssFired()).toBe(false);
  });
});

const SELECT = 'SELECT qty FROM stock WHERE item = ? FOR UPDATE';
const UPDATE = 'UPDATE orders SET status = ? WHERE id = ?';

function sqlItem(instance: number, tx: string, elapsed: number, text: string) {
  return activeItem(instance, tx, elapsed, { state: 'SQL', state_detail: untrusted(text) });
}

/** Three requests on one statement (the longest 4.1 s), one on another, one in a method. */
function runningSnapshot() {
  return activeSnapshot(
    [activeInstance(1, 'order-1'), activeInstance(2, 'order-2')],
    [
      sqlItem(1, '101', 3200, SELECT),
      sqlItem(2, '201', 900, SELECT),
      sqlItem(2, '202', 4100, SELECT),
      sqlItem(1, '102', 500, UPDATE),
      activeItem(1, '103', 9000),
    ],
  );
}

function runningRows(): HTMLElement[] {
  const element = document.querySelector<HTMLElement>('[data-table-id="stats-sql-running"]');
  return element === null ? [] : within(element).getAllByTestId('data-table-row');
}

/** Opens the socket and acknowledges the `active` subscription; returns its id. */
async function activeSubscription(): Promise<{ socket: FakeSocket; id: string }> {
  const socket = sockets.last();
  act(() => {
    socket.serverOpen();
  });
  await waitFor(() => {
    expect(socket.framesOf('subscribe').some((frame) => frame.topic === 'active')).toBe(true);
  }, FIND);
  act(() => {
    socket.ackAll();
  });
  const frame = socket.framesOf('subscribe').find((f) => f.topic === 'active');
  return { socket, id: String(frame?.id) };
}

describe('T-UI-053 running now (docs/15 §9.13, ADR-0010 C-265 (4))', () => {
  it('T-UI-053 groups the requests running SQL above the Top N with the lock wait badge', async () => {
    stub.on(LIST, () => envelope(sqlRows()));
    stub.on(ACTIVE, () =>
      envelope(runningSnapshot(), { generated_at: '2026-11-23T10:00:02.000Z' }),
    );
    await open(RANGE_QUERY);
    const card = screen.getByTestId('stats-sql-running');
    await waitFor(() => {
      expect(card).toHaveAttribute('data-state', 'ready');
    }, FIND);
    expect(stub.calls(ACTIVE)[0]?.query.get('kind')).toBe('ALL');
    expect(card).toHaveAttribute('data-requests', '4');
    // The card comes before the Top N table.
    expect(card.compareDocumentPosition(table()) & Node.DOCUMENT_POSITION_FOLLOWING).toBeTruthy();
    const rows = runningRows();
    expect(
      rows.map((row) => [row.getAttribute('data-count'), row.getAttribute('data-longest')]),
    ).toEqual([
      ['3', '4100'],
      ['1', '500'],
    ]);
    expect(rows.map((row) => row.getAttribute('data-lock-wait'))).toEqual(['true', 'false']);
    const badge = within(rows[0] as HTMLElement).getByTestId('stats-sql-lock-wait');
    expect(badge).toHaveTextContent('Possible lock wait');
    // No monitored database is called (the fleet status read answers 404 here): the tooltip
    // says the locks are not collected and the badge is not a link (docs/26 §2.4, C-326).
    expect(badge).toHaveTextContent('locks inside the database are not collected');
    expect(badge.tagName).not.toBe('A');
    expect(within(rows[1] as HTMLElement).queryByTestId('stats-sql-lock-wait')).toBeNull();
    expect(
      within(rows[0] as HTMLElement).getByTestId('stats-sql-running-instances'),
    ).toHaveTextContent('order-2, order-1');
    expect(
      [...(rows[0] as HTMLElement).querySelectorAll('.safe-text')].some(
        (el) => el.textContent === SELECT,
      ),
    ).toBe(true);
    expect(screen.getByTestId('stats-sql-running-as-of')).toHaveTextContent(
      '4 requests running SQL',
    );
  });

  it('T-UI-053 a push replaces the snapshot; a group opens the active screen filtered to state SQL', async () => {
    stub.on(LIST, () => envelope(sqlRows()));
    stub.on(ACTIVE, () =>
      envelope(activeSnapshot([activeInstance(1, 'order-1')], [activeItem(1, '101', 4000)]), {
        generated_at: '2026-11-23T10:00:02.000Z',
      }),
    );
    const user = userEvent.setup();
    const app = await open(RANGE_QUERY);
    const card = screen.getByTestId('stats-sql-running');
    await waitFor(() => {
      expect(card).toHaveAttribute('data-state', 'empty');
    }, FIND);
    expect(within(card).getByTestId('stats-sql-running-empty')).toHaveTextContent(
      'No SQL statement is running right now.',
    );
    const { socket, id } = await activeSubscription();
    act(() => {
      socket.serverSend({
        op: 'push',
        id,
        topic: 'active',
        t: '2026-11-23T10:00:07.000Z',
        data: runningSnapshot(),
      });
    });
    await waitFor(() => {
      expect(card).toHaveAttribute('data-state', 'ready');
    }, FIND);
    expect(runningRows()).toHaveLength(2);
    const openLink = within(card).getByTestId('stats-sql-running-open');
    expect(
      parseUrl(CommonQ, openLink.getAttribute('href')?.split('?')[1] ?? '').state.filters,
    ).toEqual([{ field: 'state', op: 'eq', value: 'SQL' }]);
    await user.click(runningRows()[0] as HTMLElement);
    await waitFor(() => {
      expect(app.router.state.location.pathname).toBe('/apps/1/active');
    }, FIND);
    expect(parseUrl(CommonQ, app.router.state.location.search).state.filters).toEqual([
      { field: 'state', op: 'eq', value: 'SQL' },
    ]);
  });

  it('T-UI-053 a failed snapshot fails the card only', async () => {
    stub.on(LIST, () => envelope(sqlRows()));
    stub.on(ACTIVE, () => errorBody(500, 'internal', { requestId: 'req-active' }));
    await open(RANGE_QUERY);
    const error = await screen.findByTestId('stats-sql-running-error', {}, FIND);
    expect(error).toHaveTextContent('req-active');
    expect(screen.getByTestId('stats-sql')).toHaveAttribute('data-state', 'ready');
  });
});

describe('T-UI-503 lock wait badge to the live sessions (docs/26 §2.4, ADR-0011 C-326)', () => {
  it('T-UI-503 opens the live sessions of the monitored databases the application calls', async () => {
    stub.on(LIST, () => envelope(sqlRows()));
    stub.on(ACTIVE, () =>
      envelope(runningSnapshot(), { generated_at: '2026-11-23T10:00:02.000Z' }),
    );
    stub.on('GET /api/v1/databases/dbm/fleet/status', () =>
      envelope({
        monitored: 2,
        statuses: { critical: 0, warning: 1, ok: 1, collection_failed: 0 },
        unmonitored: 0,
        truncated: false,
        longest_blocking_seconds: 42,
        longest_blocking_entity_id: '5',
        longest_blocking_name: 'orders-db',
        changes: {
          from: '2026-11-22T10:00:00Z',
          to: '2026-11-23T10:00:00Z',
          role_changes: 0,
          plan_cost_changes: 0,
          setting_changes: 0,
          deadlocks: 0,
          cloud_events: 0,
        },
      }),
    );
    await open(RANGE_QUERY);
    const card = screen.getByTestId('stats-sql-running');
    await waitFor(() => {
      expect(card).toHaveAttribute('data-state', 'ready');
    }, FIND);
    await waitFor(() => {
      expect(
        within(runningRows()[0] as HTMLElement).getByTestId('stats-sql-lock-wait'),
      ).toHaveAttribute('data-live', 'true');
    }, FIND);
    const badge = within(runningRows()[0] as HTMLElement).getByTestId('stats-sql-lock-wait');
    expect(badge.getAttribute('href')).toBe('/databases/live?caller=1');
    expect(badge).toHaveTextContent('Open the live sessions');
    expect(stub.calls('GET /api/v1/databases/dbm/fleet/status')[0]?.query.get('caller')).toBe('1');
  });
});
