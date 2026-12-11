// SPDX-License-Identifier: Apache-2.0
//
// T-UI-575: the group tabs of the XLog drag analysis (ADR-0011 C-331 (3)(5), SEC-138): the request
// is the selection's question (time band, filters, y range of the perspective), the answer is a
// table sorted as the server sent it, a row filters the transaction list by its value, and the
// states idle, empty, error and "not collected" (user or IP in a masked or off application: a
// statement, not an error). Group keys and names are collected text (SEC-60).
// Requirements (test/README.md §5): { type: 'req', description: 'F-U02' }, { type: 'req', description: 'SEC-138' }
import { QueryClientProvider } from '@tanstack/react-query';
import { fireEvent, render, screen, waitFor, within } from '@testing-library/react';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';

import {
  envelope,
  errorBody,
  installApiStub,
  uninstallApiStub,
  type ApiStub,
} from '../../../../test/apiStub';
import { createQueryClient } from '../../../api/queryClient';
import type { XLogSearchQuery } from '../../../api/transactionSearch';
import { untrusted } from '../../../api/untrusted';
import { withI18n } from '../../../components/testing/withI18n';
import { findInjectedMarkup, XSS_PAYLOADS } from '../../../components/testing/xssPayloads';
import type { Filter } from '../../../state/urlState';
import { SEL_UNBOUNDED_MS } from '../data/selection';

import { AnalysisTabs } from './AnalysisTabs';
import { isNotCollected, toXlogGroupsRequest } from './xlogGroupsApi';
import { filtersForGroup, XLogGroupsPanel, type GroupTab } from './XLogGroupsPanel';

const GROUPS = 'GET /api/v1/apps/7/xlog/groups';
const T0 = Math.floor(Date.now() / 3_600_000) * 3_600_000 - 3_600_000;
const SEL = { msMin: 200, msMax: 3_000, tsFrom: T0 + 60_000, tsTo: T0 + 120_000 };

function query(partial: Partial<XLogSearchQuery> = {}): XLogSearchQuery {
  return {
    time: { kind: 'absolute', from: T0, to: T0 + 600_000 },
    kind: 'HTTP',
    filters: [],
    sel: SEL,
    ...partial,
  };
}

function groupsBody(groups: Record<string, unknown>[], truncated = false) {
  return envelope({ groups, total: truncated ? groups.length + 10 : groups.length, truncated });
}

let stub: ApiStub;

beforeEach(() => {
  stub = installApiStub();
});

afterEach(() => {
  uninstallApiStub();
});

function renderPanel(tab: GroupTab, q: XLogSearchQuery = query()) {
  const onFilter = vi.fn<(filters: Filter[]) => void>();
  const I18n = withI18n('en');
  render(
    <I18n>
      <QueryClientProvider client={createQueryClient()}>
        <XLogGroupsPanel appId={7} query={q} tab={tab} onFilter={onFilter} />
      </QueryClientProvider>
    </I18n>,
  );
  return { onFilter };
}

describe('T-UI-575 group request of a selection (C-331 (3))', () => {
  it('T-UI-575 sends the time band, the XLog filters and the response time range as min/max', () => {
    const filters: Filter[] = [
      { field: 'service', op: 'eq', value: untrusted('42') },
      { field: 'elapsed_ms', op: 'gte', value: untrusted('500') },
      { field: 'user', op: 'eq', value: untrusted('alice') },
    ];
    const call = toXlogGroupsRequest(7, query({ filters }), 'instance');
    expect(call?.query).toEqual({
      from: new Date(SEL.tsFrom).toISOString(),
      to: new Date(SEL.tsTo + 1).toISOString(),
      kind: 'HTTP',
      group_by: 'instance',
      limit: 50,
      service: ['42'],
      // The selection (200..3,000) narrowed by f.elapsed_ms.gte=500.
      min_ms: 500,
      max_ms: 3_000,
    });
    // The user filter is not an XLog API filter: listed, never emulated.
    expect(call?.unapplied.map((u) => u.filter.field)).toEqual(['user']);
  });

  it('T-UI-575 sends another perspective as y, y_min and y_max; an open top is not sent', () => {
    const call = toXlogGroupsRequest(
      7,
      query({ y: 'sql_time_ms', sel: { ...SEL, msMax: SEL_UNBOUNDED_MS } }),
      'service',
    );
    expect(call?.query).toMatchObject({ y: 'sql_time_ms', y_min: 200 });
    expect(call?.query).not.toHaveProperty('y_max');
    expect(call?.query).not.toHaveProperty('min_ms');
    expect(call?.query).not.toHaveProperty('max_ms');
    expect(toXlogGroupsRequest(7, query({ sel: undefined }), 'service')).toBeNull();
  });

  it('T-UI-575 a row replaces the field filter with its value (IP = remote_ip, error = error_class)', () => {
    const before: Filter[] = [
      { field: 'remote_ip', op: 'eq', value: untrusted('10.0.0.1') },
      { field: 'remote_ip', op: 'ne', value: untrusted('10.0.0.9') },
      { field: 'kind', op: 'eq', value: untrusted('x') },
    ];
    expect(filtersForGroup(before, 'ip', '10.0.0.2')).toEqual([
      { field: 'remote_ip', op: 'ne', value: '10.0.0.9' },
      { field: 'kind', op: 'eq', value: 'x' },
      { field: 'remote_ip', op: 'eq', value: '10.0.0.2' },
    ]);
    expect(filtersForGroup([], 'error', '123')).toEqual([
      { field: 'error_class', op: 'eq', value: '123' },
    ]);
    expect(filtersForGroup([], 'trace', 'ab')?.[0]?.field).toBe('trace');
  });
});

describe('T-UI-575 group tab states (C-331 (5))', () => {
  it('T-UI-575 shows the groups in server order with count, errors, avg, max and sum; a row filters', async () => {
    stub.on(GROUPS, () =>
      groupsBody([
        {
          key: '11',
          label: 'GET /orders',
          count: 120,
          errors: 3,
          avg_ms: 250,
          max_ms: 2_000,
          sum_ms: 30_000,
        },
        { key: '12', label: null, count: 7, errors: 0, avg_ms: 90, max_ms: 120, sum_ms: 630 },
      ]),
    );
    const { onFilter } = renderPanel('service');
    const table = await screen.findByTestId('xlog-groups-table');
    expect(screen.getByTestId('xlog-groups')).toHaveAttribute('data-state', 'ready');
    const rows = within(table).getAllByTestId('xlog-groups-row');
    expect(rows.map((row) => row.getAttribute('data-key'))).toEqual(['11', '12']);
    expect(rows[0]).toHaveTextContent('GET /orders');
    // Count, errors, average, maximum and sum, in that order.
    expect(
      within(rows[0] as HTMLElement)
        .getAllByRole('cell')
        .map((cell) => cell.textContent),
    ).toEqual(['120', '3', '250ms', '2,000ms', '30s']);
    // No name: the key itself.
    expect(rows[1]).toHaveTextContent('12');
    const request = stub.calls(GROUPS)[0];
    expect(request?.query.get('group_by')).toBe('service');
    fireEvent.click(within(rows[0] as HTMLElement).getByRole('button'));
    expect(onFilter).toHaveBeenCalledWith([{ field: 'service', op: 'eq', value: '11' }]);
  });

  it('T-UI-575 count perspectives show counts, not durations', async () => {
    stub.on(GROUPS, () =>
      groupsBody([
        { key: '5', label: 'web-1', count: 4, errors: 0, avg_ms: 2.5, max_ms: 9, sum_ms: 10 },
      ]),
    );
    renderPanel('instance', query({ y: 'sql_count' }));
    const row = await screen.findByTestId('xlog-groups-row');
    expect(row).toHaveTextContent('2.5');
    expect(row).not.toHaveTextContent('ms');
    expect(screen.getByTestId('xlog-groups-unit')).toHaveTextContent('SQL count');
    expect(stub.calls(GROUPS)[0]?.query.get('y')).toBe('sql_count');
  });

  it('T-UI-575 user or IP not collected is a statement, not an error', async () => {
    stub.on(GROUPS, () =>
      errorBody(400, 'unsupported_value', {
        details: [{ field: 'group_by', reason: 'not_collected' }],
      }),
    );
    renderPanel('ip');
    const notice = await screen.findByTestId('xlog-groups-not-collected');
    expect(notice).toHaveTextContent(/IP/);
    expect(screen.getByTestId('xlog-groups')).toHaveAttribute('data-state', 'notCollected');
    expect(screen.queryByTestId('xlog-groups-error')).toBeNull();
    // Not asked again: the application's mode does not change by retrying.
    expect(stub.calls(GROUPS)).toHaveLength(1);
  });

  it('T-UI-575 other failures are errors with a retry; an empty answer says so', async () => {
    stub.on(GROUPS, () => errorBody(400, 'range_invalid'));
    renderPanel('user');
    await screen.findByTestId('xlog-groups-error');
    expect(isNotCollected(new Error('x'))).toBe(false);
    uninstallApiStub();
    stub = installApiStub();
    stub.on(GROUPS, () => groupsBody([]));
    fireEvent.click(screen.getByRole('button', { name: /retry/i }));
    await waitFor(() => {
      expect(screen.getByTestId('xlog-groups')).toHaveAttribute('data-state', 'empty');
    });
  });

  it('T-UI-575 without a selection nothing is asked', () => {
    renderPanel('trace', query({ sel: undefined }));
    expect(screen.getByTestId('xlog-groups')).toHaveAttribute('data-state', 'idle');
    expect(stub.calls(GROUPS)).toHaveLength(0);
  });

  it('T-UI-575 says when only the largest groups are shown', async () => {
    stub.on(GROUPS, () =>
      groupsBody([{ key: 'a', count: 2, errors: 0, avg_ms: 1, max_ms: 1, sum_ms: 2 }], true),
    );
    renderPanel('user');
    expect(await screen.findByTestId('xlog-groups-truncated')).toHaveTextContent('1 largest of 11');
  });

  it('T-UI-575 renders collected keys and names as text (SEC-60)', async () => {
    stub.on(GROUPS, () =>
      groupsBody(
        XSS_PAYLOADS.map((payload, i) => ({
          key: payload,
          label: i % 2 === 0 ? payload : null,
          count: 10 - (i % 10),
          errors: 0,
          avg_ms: 1,
          max_ms: 1,
          sum_ms: 1,
        })),
      ),
    );
    renderPanel('user');
    await screen.findByTestId('xlog-groups-table');
    expect(findInjectedMarkup(screen.getByTestId('xlog-groups'))).toEqual([]);
  });

  it('T-UI-575 the tabs move with the arrow keys and name the chosen tab', () => {
    const onChange = vi.fn();
    const I18n = withI18n('en');
    render(
      <I18n>
        <AnalysisTabs active="service" onChange={onChange}>
          <p>panel</p>
        </AnalysisTabs>
      </I18n>,
    );
    const tabs = screen.getAllByRole('tab');
    expect(tabs.map((tab) => tab.textContent)).toEqual([
      'Transactions',
      'Service',
      'Instance',
      'User',
      'IP',
      'Trace',
      'Error',
    ]);
    const selected = screen.getByRole('tab', { selected: true });
    expect(selected).toHaveTextContent('Service');
    expect(screen.getByRole('tabpanel')).toHaveAttribute('aria-labelledby', selected.id);
    fireEvent.keyDown(selected, { key: 'ArrowRight' });
    expect(onChange).toHaveBeenLastCalledWith('instance');
    fireEvent.keyDown(selected, { key: 'Home' });
    expect(onChange).toHaveBeenLastCalledWith('transactions');
  });
});
