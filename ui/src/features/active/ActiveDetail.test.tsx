// SPDX-License-Identifier: Apache-2.0
//
// Running SQL and external calls, the opened row and the profile so far (docs/15 §9.6, JENNIFER P0
// (5), ADR-0011 C-319): T-UI-385 the view segment (URL view=all|sql|http), T-UI-386 the running SQL
// columns (step time, stage, database, rows, SQL count; bind values only from the single-transaction
// response), T-UI-387 step_detail_restricted, T-UI-388 the partial profile (approximate, running).
import { fireEvent, screen, waitFor, within } from '@testing-library/react';
import { afterEach, beforeAll, beforeEach, describe, expect, it, vi } from 'vitest';

import { envelope, installApiStub, uninstallApiStub, type ApiStub } from '../../../test/apiStub';
import {
  PRELOAD_TIMEOUT_MS,
  preloadRoutes,
  renderApp,
  resetShellState,
  signedIn,
} from '../../../test/renderApp';
import type { ActiveDetail, ActiveTransactions } from '../../api/active';
import { untrusted } from '../../api/untrusted';
import { resetWrittenUrls } from '../../state/useUrlState';
import { MISSING_DASH } from '../../utils/missing';
import { commandView } from '../instances/commands/testing/fixtures';

import { activeInstance, activeItem, activeSnapshot } from './testing/fixtures';

/** Requirements of every titled test in this file (test/README.md §5). */
export const REQ = { type: 'req', description: 'C-319' };

const FIND = { timeout: 5000 };
const ACTIVE = 'GET /api/v1/apps/1/active';
const SQL_TX = '101';
const FETCH_TX = '102';
const HTTP_TX = '103';
const METHOD_TX = '104';
const DETAIL = `GET /api/v1/apps/1/active/${SQL_TX}`;
const POST = 'POST /api/v1/instances/1/commands';

let stub: ApiStub;

function snapshot(): ActiveTransactions {
  return activeSnapshot(
    [activeInstance(1, 'order-1')],
    [
      activeItem(1, SQL_TX, 9_000, {
        state: 'SQL',
        state_detail: untrusted('select * from orders where id = ?'),
        step_elapsed_ms: 4_200,
        step_target: untrusted('postgresql://db:5432/shop'),
        sql_count: 27,
      }),
      activeItem(1, FETCH_TX, 8_000, {
        state: 'FETCH',
        state_detail: untrusted('select * from items'),
        step_elapsed_ms: 2_000,
        step_target: untrusted('postgresql://db:5432/shop'),
        step_rows: 12_345,
        sql_count: 3,
      }),
      activeItem(1, HTTP_TX, 7_000, {
        state: 'HTTP',
        state_detail: untrusted('http://pay.example:80'),
        step_elapsed_ms: 1_500,
        step_target: untrusted('http://pay.example:80'),
        http_detail: untrusted('POST /v1/pay'),
      }),
      activeItem(1, METHOD_TX, 6_000, { state: 'METHOD' }),
    ],
  );
}

function detail(overrides: Partial<ActiveDetail> = {}): ActiveDetail {
  const item = snapshot().items[0];
  if (item === undefined) {
    throw new Error('fixture');
  }
  return {
    ...item,
    sql_text: untrusted('select * from orders where id = ?'),
    sql_truncated: false,
    binds: null,
    params_mode: 'partial',
    step_detail_restricted: false,
    ...overrides,
  };
}

async function open(query = '', roles = ['viewer'], permissions: string[] = []) {
  stub.on(ACTIVE, () => envelope(snapshot()));
  signedIn(stub, { roles, permissions });
  const app = renderApp(`/apps/1/active${query === '' ? '' : `?${query}`}`, { language: 'en' });
  const page = await screen.findByTestId('active-page', {}, FIND);
  await waitFor(() => {
    expect(page.getAttribute('data-state')).toBe('ready');
  }, FIND);
  return app;
}

function rowIds(): string[] {
  return [...document.querySelectorAll<HTMLElement>('[data-testid^="active-row-"]')]
    .map((row) => row.getAttribute('data-testid') ?? '')
    .filter((id) => /^active-row-\d+$/.test(id))
    .map((id) => id.replace('active-row-', ''));
}

beforeAll(preloadRoutes, PRELOAD_TIMEOUT_MS);

beforeEach(() => {
  resetShellState();
  resetWrittenUrls();
  stub = installApiStub();
});

afterEach(() => {
  uninstallApiStub();
  vi.restoreAllMocks();
});

describe('active detail views (docs/15 §9.6, C-319)', () => {
  it('T-UI-385 the segment narrows the list to running SQL or external calls and writes view= to the URL', async () => {
    const app = await open('kind=ALL');
    expect(rowIds()).toEqual([SQL_TX, FETCH_TX, HTTP_TX, METHOD_TX]);
    fireEvent.click(screen.getByTestId('active-view-sql'));
    await waitFor(() => {
      expect(rowIds()).toEqual([SQL_TX, FETCH_TX]);
    });
    expect(app.url()).toContain('view=sql');
    fireEvent.click(screen.getByTestId('active-view-http'));
    await waitFor(() => {
      expect(rowIds()).toEqual([HTTP_TX]);
    });
    expect(screen.getByTestId(`active-cell-call-${HTTP_TX}`)).toHaveTextContent('POST /v1/pay');
    fireEvent.click(screen.getByTestId('active-view-all'));
    await waitFor(() => {
      expect(rowIds()).toHaveLength(4);
    });
  });

  it('T-UI-385 view=sql in the URL opens the running SQL view; grouping counts by statement', async () => {
    await open('kind=ALL&view=sql');
    expect(rowIds()).toEqual([SQL_TX, FETCH_TX]);
    fireEvent.click(screen.getByTestId('active-group-toggle'));
    const groups = await screen.findByTestId('active-groups');
    expect(within(groups).getAllByRole('row')).toHaveLength(3);
  });

  it('T-UI-386 running SQL columns: step time, stage with rows read, database, SQL count with the N+1 badge; no bind value in a row', async () => {
    await open('kind=ALL&view=sql');
    expect(screen.getByTestId(`active-cell-step-elapsed-${SQL_TX}`)).toHaveAttribute(
      'data-value',
      '4200',
    );
    expect(screen.getByTestId(`active-cell-stage-${SQL_TX}`)).toHaveTextContent('Executing');
    expect(screen.getByTestId(`active-cell-stage-${FETCH_TX}`)).toHaveTextContent(
      'Reading 12,345 rows',
    );
    expect(screen.getByTestId(`active-cell-target-${SQL_TX}`)).toHaveTextContent(
      'postgresql://db:5432/shop',
    );
    expect(screen.getByTestId(`active-cell-statement-${SQL_TX}`)).toHaveTextContent(
      'select * from orders where id = ?',
    );
    expect(screen.getByTestId(`active-nplus1-${SQL_TX}`)).toBeInTheDocument();
    expect(screen.queryByTestId(`active-nplus1-${FETCH_TX}`)).not.toBeInTheDocument();
    expect(screen.queryByTestId('active-old-agent')).not.toBeInTheDocument();
    expect(document.body.textContent).not.toContain("'kim'");
  });

  it('T-UI-386 bind values come only from the single-transaction response, with the mode badge', async () => {
    stub.on(DETAIL, () =>
      envelope(
        detail({ binds: [untrusted("1='kim'"), untrusted('2=42')], params_mode: 'partial' }),
      ),
    );
    await open('kind=ALL&view=sql');
    expect(document.body.textContent).not.toContain("1='kim'");
    fireEvent.click(screen.getByTestId(`active-row-${SQL_TX}`));
    const panel = await screen.findByTestId('active-detail', {}, FIND);
    await within(panel).findByTestId('active-detail-bind-0', {}, FIND);
    expect(within(panel).getByTestId('active-detail-bind-0')).toHaveTextContent("1='kim'");
    expect(within(panel).getByTestId('active-detail-mode')).toHaveTextContent('partial');
    expect(within(panel).getByTestId('active-detail-sql')).toBeInTheDocument();
    expect(stub.calls(DETAIL)[0]?.query.get('instance')).toBe('1');
  });

  it('T-UI-387 step_detail_restricted shows "permission needed" and no value', async () => {
    stub.on(DETAIL, () =>
      envelope(
        detail({ binds: null, params_mode: 'masked_by_role', step_detail_restricted: true }),
      ),
    );
    await open('kind=ALL&view=sql');
    fireEvent.click(screen.getByTestId(`active-row-${SQL_TX}`));
    const restricted = await screen.findByTestId('active-detail-restricted', {}, FIND);
    expect(restricted).toHaveTextContent('pii.view');
    expect(screen.getByTestId('active-detail-mode')).toHaveTextContent('masked by role');
    expect(screen.queryByTestId('active-detail-bind-0')).not.toBeInTheDocument();
  });

  it('T-UI-388 profile so far: operator requests active_profile, the modal shows approximate and running steps', async () => {
    const id = '0a1b2c3d-4e5f-4a6b-8c7d-0000000000ff';
    stub.on(DETAIL, () => envelope(detail()));
    stub.on(POST, () => envelope({ command_id: id, status: 'queued', ttl_s: 60 }, {}, 202));
    stub.on(`GET /api/v1/commands/${id}`, () =>
      envelope(
        commandView({
          command_id: id,
          instance_id: 1,
          type: 'active_profile',
          args: { tx_id: SQL_TX },
          status: 'done',
        }),
      ),
    );
    stub.on(`GET /api/v1/commands/${id}/result`, () =>
      envelope({
        command_id: id,
        type: 'active_profile',
        instance_id: 1,
        format: 'json',
        content_type: 'application/json',
        truncated: false,
        size_bytes: 900,
        threads: null,
        deadlocks: null,
        text: null,
        active_profile: {
          tx_id: SQL_TX,
          captured_at: new Date(Date.now() - 2_000).toISOString(),
          elapsed_ms: 9_000,
          approximate: true,
          total_steps: 2,
          summarized: true,
          truncated: false,
          params_mode: 'partial',
          steps: [
            {
              seq: 1,
              parent_seq: 0,
              type: 'HTTP',
              start_offset_ms: 10,
              elapsed_ms: 40,
              running: false,
              name: 'http://pay.example:80',
              error: false,
              repeat: 1,
              url: 'GET pay.example/v1/x',
            },
            {
              seq: 2,
              parent_seq: 0,
              type: 'SQL',
              start_offset_ms: 100,
              elapsed_ms: 8_900,
              running: true,
              sql: 'select * from orders where id = ?',
              sql_id: '42',
              error: false,
              repeat: 1,
              params: "1='kim'",
              params_mode: 'partial',
            },
          ],
        },
      }),
    );
    await open('kind=ALL&view=sql', ['operator']);
    fireEvent.click(screen.getByTestId(`active-row-${SQL_TX}`));
    const button = await screen.findByTestId('active-action-profile', {}, FIND);
    fireEvent.click(button);
    const modal = await screen.findByTestId('active-profile-modal', {}, FIND);
    await within(modal).findByTestId('active-profile', {}, { timeout: 8000 });
    expect(stub.calls(POST)[0]?.body).toEqual({ type: 'active_profile', args: { tx_id: SQL_TX } });
    expect(within(modal).getByTestId('active-profile-approximate')).toHaveTextContent(
      'Approximate copy',
    );
    expect(within(modal).getByTestId('active-profile-summarized')).toBeInTheDocument();
    expect(within(modal).getByTestId('active-profile-step-2')).toHaveAttribute(
      'data-running',
      'true',
    );
    expect(within(modal).getByTestId('active-profile-running-2')).toHaveTextContent('Running');
    expect(within(modal).getByTestId('active-profile-step-1')).toHaveAttribute(
      'data-running',
      'false',
    );
  });

  it('T-UI-388 a viewer sees the profile action disabled with the reason; nothing is requested', async () => {
    stub.on(DETAIL, () => envelope(detail()));
    await open('kind=ALL&view=sql', ['viewer']);
    fireEvent.click(screen.getByTestId(`active-row-${SQL_TX}`));
    const button = await screen.findByTestId('active-action-profile', {}, FIND);
    expect(button).toHaveAttribute('aria-disabled', 'true');
    fireEvent.click(button);
    expect(stub.calls(POST)).toHaveLength(0);
  });

  it('T-UI-386 an agent that sends no step detail: dashes and one notice in the SQL view', async () => {
    stub.on(ACTIVE, () =>
      envelope(
        activeSnapshot(
          [activeInstance(1, 'order-1')],
          [
            activeItem(1, SQL_TX, 9_000, {
              state: 'SQL',
              state_detail: untrusted('select 1'),
            }),
          ],
        ),
      ),
    );
    signedIn(stub, {});
    renderApp('/apps/1/active?kind=ALL&view=sql', { language: 'en' });
    await screen.findByTestId('active-old-agent', {}, FIND);
    expect(screen.getByTestId(`active-cell-step-elapsed-${SQL_TX}`)).toHaveTextContent(
      MISSING_DASH,
    );
  });
});
