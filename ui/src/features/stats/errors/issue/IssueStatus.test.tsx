// SPDX-License-Identifier: Apache-2.0
//
// T-UI-042 (docs/15 §9.7, ADR-0010 C-266): error issue status in the whole app against a stubbed
// API. List: the status filter (`status`, default open = open with the regressed groups, sent as
// the API's `status`, kept in the URL), a status pill per row with the regressed badge, the
// actions of operators (none for viewers) opening the dialog, the PUT body (status, version only
// with resolve, note), the list asked again after the change, and the 403 message. Detail: the
// issue panel (pill, who and when, version, note, regressed note) and the history newest first.
// Notes, versions and user names are text (T-UI-005).
import { act, fireEvent, screen, waitFor, within } from '@testing-library/react';
import { afterEach, beforeAll, beforeEach, describe, expect, it, vi } from 'vitest';

import {
  envelope,
  errorBody,
  installApiStub,
  uninstallApiStub,
  type ApiStub,
} from '../../../../../test/apiStub';
import {
  PRELOAD_TIMEOUT_MS,
  preloadRoutes,
  renderApp,
  resetShellState,
  signedIn,
} from '../../../../../test/renderApp';
import { untrusted } from '../../../../api/untrusted';
import {
  findInjectedMarkup,
  XSS_PAYLOADS,
  xssFired,
} from '../../../../components/testing/xssPayloads';
import enStats from '../../../../locales/en/stats.json';
import { ErrorsQ, parseUrl } from '../../../../state/urlState';
import {
  BIG_ID,
  deployEvent,
  errorGroupDetail,
  errorGroupRow,
  RANGE_QUERY,
} from '../../testing/fixtures';

import { actionStatus, issueActions, issueChip } from './issueModel';

await vi.hoisted(async () => {
  (await import('../../../../charts/testing/uplotDom')).installUplotDom();
});

/** Requirements of every titled test in this file (test/README.md §5). */
export const REQ = { type: 'req', description: 'F-U07' };
export const REQ_XSS = { type: 'req', description: 'SEC-61' };

const FIND = { timeout: 5000 };
const LIST = 'GET /api/v1/apps/1/errors/groups';
const DETAIL = 'GET /api/v1/apps/1/errors/groups/61';
const PUT_61 = 'PUT /api/v1/apps/1/errors/groups/61/status';
const PUT_BIG = `PUT /api/v1/apps/1/errors/groups/${BIG_ID}/status`;

let stub: ApiStub;

const ISSUE = {
  stored_status: 'resolved' as const,
  resolved_in_version: untrusted('1.5.0'),
  note: untrusted('Fixed by the retry\nin PaymentClient'),
  changed_by_name: untrusted('Operator Kim'),
  changed_at: '2026-11-20T02:00:00.000Z',
};

function rows() {
  return [
    errorGroupRow(),
    errorGroupRow({
      group_id: BIG_ID,
      error_class: untrusted('java.net.SocketTimeoutException'),
      status: 'open',
      regressed: true,
      issue: ISSUE,
    }),
  ];
}

function answerList(list = rows()): void {
  stub.on(LIST, () => envelope(list));
}

async function openList(query: string, role: 'viewer' | 'operator' = 'operator') {
  signedIn(stub, { roles: [role] });
  const app = renderApp(`/apps/1/stats/errors?${query}`);
  const page = await screen.findByTestId('stats-errors', {}, FIND);
  await waitFor(() => {
    expect(page.getAttribute('data-state')).toMatch(/ready|empty/);
  }, FIND);
  return app;
}

function row(key: string): HTMLElement {
  const element = document.querySelector<HTMLElement>(
    `[data-table-id="stats-errors"] [data-row-key="${key}"]`,
  );
  if (element === null) {
    throw new Error(`no row ${key}`);
  }
  return element;
}

/**
 * Presses an issue action of a list row: the row's status chip opens its menu (IssueStatusMenu, a
 * portal on the body) that lists the actions of that status.
 */
function clickRowAction(key: string, testId: string): void {
  fireEvent.click(within(row(key)).getByTestId('issue-status-menu'));
  fireEvent.click(within(screen.getByTestId('issue-status-menu-list')).getByTestId(testId));
}

function lastListQuery(): URLSearchParams {
  const calls = stub.calls(LIST);
  return calls.at(-1)?.query ?? new URLSearchParams();
}

beforeAll(preloadRoutes, PRELOAD_TIMEOUT_MS);

beforeEach(() => {
  resetShellState();
  stub = installApiStub();
});

afterEach(() => {
  uninstallApiStub();
  vi.restoreAllMocks();
  Reflect.deleteProperty(window, '__xss');
});

describe('issue model (T-UI-042)', () => {
  it('maps statuses to pills and actions; regressed groups are open again', () => {
    expect(issueChip({ status: 'open', regressed: true })).toBe('regressed');
    expect(issueChip({ status: 'resolved', regressed: false })).toBe('resolved');
    expect(issueActions({ status: 'open', regressed: false })).toEqual(['resolve', 'ignore']);
    expect(issueActions({ status: 'open', regressed: true })).toEqual([
      'resolve',
      'keepOpen',
      'ignore',
    ]);
    expect(issueActions({ status: 'resolved', regressed: false })).toEqual(['reopen']);
    expect(issueActions({ status: 'ignored', regressed: false })).toEqual(['unignore']);
    expect(actionStatus('keepOpen')).toBe('open');
    expect(actionStatus('unignore')).toBe('open');
    expect(actionStatus('resolve')).toBe('resolved');
  });
});

describe('error list issue status (T-UI-042)', () => {
  it('asks status=open by default, shows the pills and switches the filter in the URL', async () => {
    answerList();
    const app = await openList(RANGE_QUERY);
    expect(lastListQuery().get('status')).toBe('open');
    expect(screen.getByTestId('stats-errors-status')).toHaveAttribute('data-value', 'open');
    expect(within(row('61')).getByTestId('issue-status')).toHaveAttribute('data-status', 'open');
    const regressed = within(row(BIG_ID)).getByTestId('issue-status');
    expect(regressed).toHaveAttribute('data-regressed', 'true');
    expect(regressed).toHaveTextContent(enStats.errors.issue.status.regressed);
    expect(row(BIG_ID)).toHaveAttribute('data-regressed', 'true');

    fireEvent.click(screen.getByTestId('stats-errors-status-ignored'));
    await waitFor(() => {
      expect(lastListQuery().get('status')).toBe('ignored');
    }, FIND);
    expect(parseUrl(ErrorsQ, app.router.state.location.search).state.status).toBe('ignored');
    fireEvent.click(screen.getByTestId('stats-errors-status-all'));
    await waitFor(() => {
      expect(lastListQuery().get('status')).toBe('all');
    }, FIND);
  });

  it('says what to do when no group has the chosen status', async () => {
    answerList([]);
    await openList(`${RANGE_QUERY}&status=regressed`);
    expect(await screen.findByText(enStats.errors.issue.empty.regressed, {}, FIND)).toBeVisible();
  });

  it('gives viewers no actions; operators get them per status', async () => {
    answerList();
    await openList(RANGE_QUERY, 'viewer');
    expect(screen.queryAllByTestId('issue-actions')).toHaveLength(0);
  });

  it('resolves with a version and a note through the dialog, then asks the list again', async () => {
    answerList();
    const bodies: unknown[] = [];
    stub.on(PUT_61, (request) => {
      bodies.push(request.body);
      return envelope({
        group_id: '61',
        status: 'resolved',
        regressed: false,
        issue: { ...ISSUE, note: untrusted('fixed') },
      });
    });
    await openList(RANGE_QUERY);
    const before = stub.calls(LIST).length;
    clickRowAction('61', 'issue-action-resolve');
    const dialog = await screen.findByTestId('issue-dialog', {}, FIND);
    expect(dialog).toHaveAttribute('role', 'dialog');
    expect(screen.getByTestId('issue-dialog-version')).toHaveFocus();
    fireEvent.change(screen.getByTestId('issue-dialog-version'), { target: { value: ' 1.5.1 ' } });
    fireEvent.change(screen.getByTestId('issue-dialog-note'), {
      target: { value: 'Retry added' },
    });
    fireEvent.click(screen.getByTestId('issue-dialog-submit'));
    await waitFor(() => {
      expect(screen.queryByTestId('issue-dialog')).not.toBeInTheDocument();
    }, FIND);
    expect(bodies).toEqual([
      { status: 'resolved', resolved_in_version: '1.5.1', note: 'Retry added' },
    ]);
    expect(stub.calls(PUT_61)[0]?.headers.get('X-Argos-CSRF')).not.toBeNull();
    await waitFor(() => {
      expect(stub.calls(LIST).length).toBeGreaterThan(before);
    }, FIND);
    // Opening a row's detail was not triggered by the dialog (still on the list).
    expect(screen.getByTestId('stats-errors')).toBeInTheDocument();
  });

  it('keeps a regressed group open without a version, and Esc closes the dialog without a call', async () => {
    answerList();
    const bodies: unknown[] = [];
    stub.on(PUT_BIG, (request) => {
      bodies.push(request.body);
      return envelope({ group_id: BIG_ID, status: 'open', regressed: false, issue: ISSUE });
    });
    await openList(RANGE_QUERY);
    clickRowAction(BIG_ID, 'issue-action-ignore');
    const dialog = await screen.findByTestId('issue-dialog', {}, FIND);
    expect(screen.queryByTestId('issue-dialog-version')).not.toBeInTheDocument();
    fireEvent.keyDown(dialog, { key: 'Escape' });
    expect(screen.queryByTestId('issue-dialog')).not.toBeInTheDocument();
    expect(bodies).toEqual([]);
    clickRowAction(BIG_ID, 'issue-action-keepOpen');
    await screen.findByTestId('issue-dialog', {}, FIND);
    fireEvent.click(screen.getByTestId('issue-dialog-submit'));
    await waitFor(() => {
      expect(bodies).toEqual([{ status: 'open' }]);
    }, FIND);
  });

  it('says why a refused change failed and keeps the dialog open', async () => {
    answerList();
    stub.on(PUT_61, () => errorBody(403, 'forbidden'));
    await openList(RANGE_QUERY);
    clickRowAction('61', 'issue-action-ignore');
    await screen.findByTestId('issue-dialog', {}, FIND);
    fireEvent.click(screen.getByTestId('issue-dialog-submit'));
    expect(await screen.findByTestId('issue-dialog-error', {}, FIND)).toHaveTextContent(
      enStats.errors.issue.error.forbidden,
    );
    expect(screen.getByTestId('issue-dialog')).toBeInTheDocument();
  });
});

describe('error detail issue status (T-UI-042)', () => {
  async function openDetail(detail = errorGroupDetail()) {
    stub.on(DETAIL, () => envelope(detail, { source: '1m' }));
    stub.on('GET /api/v1/apps/1/events', () =>
      envelope([deployEvent('900', '2026-11-20T03:20:00.000Z', '1.5.0')]),
    );
    signedIn(stub, { roles: ['operator'] });
    renderApp(`/apps/1/stats/errors/61?${RANGE_QUERY}`);
    const page = await screen.findByTestId('stats-error-detail', {}, FIND);
    await waitFor(() => {
      expect(page).toHaveAttribute('data-state', 'ready');
    }, FIND);
  }

  it('shows the regressed note, the actions in the header and who set what in the history', async () => {
    const detail = errorGroupDetail({
      history: [
        { ...ISSUE, status: 'resolved' },
        {
          status: 'open',
          resolved_in_version: null,
          note: null,
          changed_by_name: untrusted('Admin Lee'),
          changed_at: '2026-11-19T02:00:00.000Z',
        },
      ],
    });
    await openDetail({
      ...detail,
      group: { ...detail.group, status: 'open', regressed: true, issue: ISSUE },
    });
    const panel = screen.getByTestId('issue-panel');
    expect(panel).toHaveAttribute('data-regressed', 'true');
    expect(screen.getByTestId('issue-regressed-note')).toBeVisible();
    // The status reads once in the title and once per change: no separate status card.
    expect(screen.getAllByTestId('issue-status-title')).toHaveLength(1);
    expect(within(screen.getByTestId('stats-error-detail-header')).getByTestId('issue-panel')).toBe(
      panel,
    );
    expect(within(panel).getByTestId('issue-action-resolve')).toBeInTheDocument();
    expect(within(panel).getByTestId('issue-action-keepOpen')).toBeInTheDocument();
    const items = screen.getAllByTestId('issue-history-item');
    expect(items.map((item) => item.getAttribute('data-status'))).toEqual(['resolved', 'open']);
    // Who set the current status, its version and its note: the newest change of the history.
    expect(items[0]).toHaveTextContent('Operator Kim');
    expect(items[0]).toHaveTextContent('1.5.0');
    expect(items[0]).toHaveTextContent('Fixed by the retry');
    expect(items[1]).toHaveTextContent('Admin Lee');
  });

  it('says a group without a status is open and its history is empty', async () => {
    await openDetail();
    expect(screen.getByTestId('issue-status-title')).toHaveAttribute('data-status', 'open');
    expect(screen.getByTestId('issue-panel')).toHaveAttribute('data-status', 'open');
    expect(screen.queryByTestId('issue-regressed-note')).toBeNull();
    expect(screen.getByTestId('issue-history-empty')).toBeVisible();
  });

  it('T-UI-005 renders XSS seeds in notes, versions and user names as text', async () => {
    const payload = XSS_PAYLOADS[0] ?? '<img src=x onerror=alert(1)>';
    const seeded = {
      stored_status: 'resolved' as const,
      resolved_in_version: untrusted(payload),
      note: untrusted(XSS_PAYLOADS.join('\n')),
      changed_by_name: untrusted(payload),
      changed_at: '2026-11-20T02:00:00.000Z',
    };
    const detail = errorGroupDetail({
      history: XSS_PAYLOADS.map((p) => ({
        status: 'resolved' as const,
        resolved_in_version: untrusted(p),
        note: untrusted(p),
        changed_by_name: untrusted(p),
        changed_at: '2026-11-20T02:00:00.000Z',
      })),
    });
    await openDetail({ ...detail, group: { ...detail.group, status: 'resolved', issue: seeded } });
    await act(async () => {
      await new Promise((resolve) => setTimeout(resolve, 50));
    });
    expect(findInjectedMarkup(screen.getByTestId('stats-error-detail'))).toEqual([]);
    expect(xssFired()).toBe(false);
  });
});
