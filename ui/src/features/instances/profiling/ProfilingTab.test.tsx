// SPDX-License-Identifier: Apache-2.0
//
// T-UI-089c: the profiling tab of the instance detail (F-A18, ADR-0010 C-279 (6)): the method
// pattern check (format, forbidden prefixes, at most 50), an administrator's start request, the
// running session with its remaining time and the early stop, read-only access for operators, the
// per-method summary with the link to the transaction of the slowest call, and collected method
// names as text.
// Requirements (test/README.md §5): { type: 'req', description: 'F-A18' }, { type: 'req', description: 'SEC-25' }, { type: 'req', description: 'SEC-61' }
import { fireEvent, render, screen, waitFor, within } from '@testing-library/react';
import { afterEach, beforeEach, describe, expect, it } from 'vitest';

import { envelope, installApiStub, uninstallApiStub, type ApiStub } from '../../../../test/apiStub';
import enCommands from '../../../locales/en/commands.json';
import { resetWrittenUrls } from '../../../state/useUrlState';
import { appTree, signIn } from '../commands/testing/fixtures';

import { checkMethods, ProfilingTab } from './ProfilingTab';

const FIND = { timeout: 5000 };
const LIST = 'GET /api/v1/instances/7/profiling-sessions';
const START = 'POST /api/v1/instances/7/profiling-sessions';
const SESSION = '0a1b2c3d-4e5f-4a6b-8c7d-0000000000f1';

let stub: ApiStub;

beforeEach(() => {
  resetWrittenUrls();
  stub = installApiStub();
});

afterEach(() => {
  uninstallApiStub();
});

function session(overrides: Record<string, unknown> = {}) {
  return {
    session_id: SESSION,
    app_id: 3,
    instance_id: 7,
    methods: ['com.example.OrderService#place*'],
    ttl_s: 600,
    status: 'active',
    requested_by: 'u-me',
    requested_by_name: 'tester',
    requested_at: '2026-12-04T10:00:00.000Z',
    started_at: '2026-12-04T10:00:01.000Z',
    ends_at: new Date(Date.now() + 120_000).toISOString(),
    ended_at: null,
    remaining_s: 120,
    end_reason: null,
    reject_code: null,
    retransformed_classes: 3,
    agent_reverted_at: null,
    ...overrides,
  };
}

function summary(methods: unknown[] = []) {
  return {
    session: session(),
    from: '2026-12-04T10:00:01.000Z',
    to: '2026-12-04T10:02:00.000Z',
    methods,
  };
}

function open(role: 'operator' | 'admin', list: unknown[] = []) {
  signIn(role);
  stub.on(LIST, () => envelope(list));
  stub.on(`GET /api/v1/profiling-sessions/${SESSION}/summary`, () =>
    envelope(
      summary([
        {
          method_id: '42',
          method: 'com.example.OrderService#place<script>',
          calls: 2,
          total_ms: 130,
          avg_ms: 65,
          max_ms: 90,
          transactions: 2,
          example_tx_id: '102',
          example_ts: '2026-12-04T10:00:03.000Z',
        },
      ]),
    ),
  );
  return render(appTree(<ProfilingTab appId={3} instanceId={7} />).element);
}

describe('T-UI-089c profiling tab', () => {
  it('checks method patterns like the server', () => {
    expect(checkMethods('com.example.A#a\n\ncom.example.B#*, com.example.A#a').items).toEqual([
      'com.example.A#a',
      'com.example.B#*',
    ]);
    expect(checkMethods('java.lang.String#length').problems).toEqual([
      { line: 1, kind: 'forbidden' },
    ]);
    expect(checkMethods('com.example.A').problems).toEqual([{ line: 1, kind: 'format' }]);
    expect(checkMethods('com.example.A#a|true').problems[0]?.kind).toBe('format');
    const many = Array.from({ length: 51 }, (_, i) => `com.example.C${String(i)}#m`).join('\n');
    expect(checkMethods(many).tooMany).toBe(true);
  });

  it('an administrator starts a session with the checked patterns and the duration', async () => {
    stub.on(START, () => envelope(session({ status: 'starting' }), {}, 202));
    open('admin');
    const field = await screen.findByTestId('profiling-methods', {}, FIND);
    fireEvent.change(field, { target: { value: 'java.lang.String#length' } });
    expect(screen.getByTestId('profiling-submit')).toBeDisabled();
    expect(screen.getByTestId('profiling-methods-hint')).toHaveTextContent('Line 1');
    fireEvent.change(field, {
      target: { value: 'com.example.OrderService#place*\ncom.example.*Repository#find*' },
    });
    fireEvent.change(screen.getByTestId('profiling-duration'), { target: { value: '5' } });
    fireEvent.click(screen.getByTestId('profiling-submit'));
    await waitFor(() => {
      expect(stub.calls(START)).toHaveLength(1);
    }, FIND);
    expect(stub.calls(START)[0]?.body).toEqual({
      methods: ['com.example.OrderService#place*', 'com.example.*Repository#find*'],
      ttl_minutes: 5,
    });
  });

  it('shows the running session with its remaining time and stops it early', async () => {
    const stop = `POST /api/v1/profiling-sessions/${SESSION}/stop`;
    stub.on(stop, () => envelope(session({ status: 'stopping' })));
    open('admin', [session()]);
    const live = await screen.findByTestId('profiling-live', {}, FIND);
    expect(live).toHaveAttribute('data-status', 'active');
    expect(screen.queryByTestId('profiling-form')).not.toBeInTheDocument();
    fireEvent.click(screen.getByTestId('profiling-stop'));
    await waitFor(() => {
      expect(stub.calls(stop)).toHaveLength(1);
    }, FIND);
  });

  it('an operator reads sessions and the summary but cannot start or stop', async () => {
    open('operator', [session()]);
    expect(await screen.findByTestId('profiling-admin-only', {}, FIND)).toHaveTextContent(
      enCommands.profiling.adminOnly,
    );
    expect(screen.queryByTestId('profiling-stop')).not.toBeInTheDocument();
    const row = await screen.findByTestId('profiling-row-42', {}, FIND);
    expect(row).toHaveTextContent('com.example.OrderService#place<script>');
    expect(row.querySelector('script')).toBeNull();
    const link = within(row).getByTestId('profiling-example-42');
    expect(link.getAttribute('href')).toContain('/apps/3/transactions/102');
    expect(screen.getByTestId(`profiling-session-${SESSION}`)).toHaveAttribute(
      'data-status',
      'active',
    );
  });

  it('a viewer gets the notice and no request', async () => {
    signIn('viewer');
    render(appTree(<ProfilingTab appId={3} instanceId={7} />).element);
    expect(await screen.findByTestId('profiling-forbidden', {}, FIND)).toBeInTheDocument();
    expect(stub.calls(LIST)).toHaveLength(0);
  });
});
