// SPDX-License-Identifier: Apache-2.0
//
// T-UI-092c, T-UI-092d: the JVM crash reports of the instance detail (F-A38, ADR-0010 C-282 (2)):
// viewers see the list (crash time, first error line, pid, file) but not the body, which is not
// even requested; operators open a report and read its stored sections as text (a collected
// `<script>` stays text); the crash event is a critical chart marker of its instance only.
// Requirements (test/README.md §5): { type: 'req', description: 'F-A38' }, { type: 'req', description: 'SEC-61' }
import { fireEvent, render, screen, waitFor } from '@testing-library/react';
import { afterEach, beforeEach, describe, expect, it } from 'vitest';

import { envelope, installApiStub, uninstallApiStub, type ApiStub } from '../../../../test/apiStub';
import enInstance from '../../../locales/en/instance.json';
import { resetWrittenUrls } from '../../../state/useUrlState';
import { appTree, signIn } from '../commands/testing/fixtures';
import { instanceMarkers } from '../header/model';

import { CrashesTab } from './CrashesTab';

const FIND = { timeout: 5000 };
const LIST = 'GET /api/v1/instances/7/crashes';
const DETAIL = 'GET /api/v1/instances/7/crashes/11';

let stub: ApiStub;

beforeEach(() => {
  resetWrittenUrls();
  stub = installApiStub();
});

afterEach(() => {
  uninstallApiStub();
});

function report(overrides: Record<string, unknown> = {}) {
  return {
    crash_id: 11,
    instance_id: 7,
    ts: '2026-12-03T10:15:30.000Z',
    file_name: 'hs_err_pid4242.log',
    file_size: 58_340,
    file_modified_at: '2026-12-03T10:15:31.000Z',
    pid: 4242,
    summary: 'SIGSEGV (0xb) at pc=0x00007f3a2c1b4e50, pid=4242, tid=4243 <img src=x>',
    body_size: 4_096,
    truncated: false,
    received_at: '2026-12-04T09:00:00.000Z',
    ...overrides,
  };
}

function open(role: 'viewer' | 'operator' | 'admin', list: unknown[]) {
  signIn(role);
  stub.on(LIST, () => envelope(list));
  stub.on(DETAIL, () =>
    envelope({
      report: report(),
      body: '#  SIGSEGV (0xb)\nNative frames:\nj  com.example.Crash.main()V+5 <script>alert(1)</script>\n',
    }),
  );
  return render(appTree(<CrashesTab instanceId={7} />).element);
}

describe('T-UI-092c JVM crash reports', () => {
  it('a viewer sees the list but not the body, which is never requested', async () => {
    open('viewer', [report(), report({ crash_id: 10, pid: 0, ts: '2026-12-01T00:00:00.000Z' })]);
    const row = await screen.findByTestId('crash-row-11', {}, FIND);
    expect(row).toHaveTextContent('SIGSEGV (0xb)');
    expect(row).toHaveTextContent('<img src=x>');
    expect(row.querySelector('img')).toBeNull();
    expect(row).toHaveTextContent('hs_err_pid4242.log');
    expect(row).toHaveTextContent('4242');
    expect(await screen.findByTestId('crash-operator-only', {}, FIND)).toHaveTextContent(
      enInstance.crashes.operatorOnly,
    );
    expect(screen.queryByTestId('crash-body')).not.toBeInTheDocument();
    expect(stub.calls(DETAIL)).toHaveLength(0);
  });

  it('an operator reads the stored sections as text', async () => {
    open('operator', [report()]);
    const body = await screen.findByTestId('crash-body', {}, FIND);
    expect(body).toHaveTextContent('com.example.Crash.main()V+5');
    expect(body).toHaveTextContent('<script>alert(1)</script>');
    expect(body.querySelector('script')).toBeNull();
    expect(stub.calls(DETAIL)).toHaveLength(1);
    expect(screen.getByTestId('crash-detail')).toHaveTextContent(enInstance.crashes.never);
  });

  it('opening another report asks for its body', async () => {
    stub.on('GET /api/v1/instances/7/crashes/10', () =>
      envelope({ report: report({ crash_id: 10 }), body: 'second' }),
    );
    open('admin', [report(), report({ crash_id: 10, truncated: true })]);
    await screen.findByTestId('crash-body', {}, FIND);
    fireEvent.click(await screen.findByTestId('crash-row-10', {}, FIND));
    await waitFor(() => {
      expect(stub.calls('GET /api/v1/instances/7/crashes/10')).toHaveLength(1);
    }, FIND);
    expect(await screen.findByTestId('crash-truncated', {}, FIND)).toBeInTheDocument();
  });

  it('no report: the empty state says where crash logs come from', async () => {
    open('viewer', []);
    expect(await screen.findByText(enInstance.crashes.empty, {}, FIND)).toBeInTheDocument();
  });
});

describe('T-UI-092d crash events as chart markers', () => {
  it('a crash event of the instance is a critical marker; another instance is left out', () => {
    const event = (id: string, instance: number) => ({
      event_id: id,
      ts: '2026-12-03T10:15:30.000Z',
      type: 'crash',
      title: 'JVM crash',
      version: null,
      detail: null,
      detail_truncated: false,
      instance_id: instance,
      actor: null,
    });
    const markers = instanceMarkers([event('a', 7), event('b', 8)] as never, 7);
    expect(markers).toHaveLength(1);
    expect(markers[0]).toMatchObject({ id: 'a', type: 'crash', severity: 'critical' });
  });
});
