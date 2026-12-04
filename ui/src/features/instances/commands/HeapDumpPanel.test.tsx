// SPDX-License-Identifier: Apache-2.0
//
// T-UI-093: the heap dump panel of the commands tab (F-A39, ADR-0010 C-282 (3), SEC-94): only
// administrators see it; the confirmation warns about the pause, the size and the secrets before
// it requests the heap_dump command; the list shows the upload progress, the download link of an
// available dump, the reason of a refused one with the way to turn heap dumps on, the path a too
// large dump stays at (as text), and deletes after a confirmation; a cooldown or a full storage
// disables the button.
// Requirements (test/README.md §5): { type: 'req', description: 'F-A39' }, { type: 'req', description: 'SEC-94' }, { type: 'req', description: 'SEC-21' }
import { fireEvent, render, screen, waitFor, within } from '@testing-library/react';
import { afterEach, beforeEach, describe, expect, it } from 'vitest';

import { envelope, installApiStub, uninstallApiStub, type ApiStub } from '../../../../test/apiStub';
import enCommands from '../../../locales/en/commands.json';
import { resetWrittenUrls } from '../../../state/useUrlState';

import { CommandsTab } from './CommandsTab';
import { appTree, instance, signIn } from './testing/fixtures';

const FIND = { timeout: 5000 };
const LIST = 'GET /api/v1/instances/7/commands';
const COOLDOWNS = 'GET /api/v1/instances/7/commands/cooldowns';
const DUMPS = 'GET /api/v1/instances/7/heap-dumps';
const POST = 'POST /api/v1/instances/7/commands';

const ID_A = '0a1b2c3d-4e5f-4a6b-8c7d-00000000d001';
const ID_B = '0a1b2c3d-4e5f-4a6b-8c7d-00000000d002';
const ID_C = '0a1b2c3d-4e5f-4a6b-8c7d-00000000d003';
const XSS = '<img src=x onerror=alert(1)>/tmp/argos-heap.hprof';

let stub: ApiStub;

beforeEach(() => {
  resetWrittenUrls();
  stub = installApiStub();
});

afterEach(() => {
  uninstallApiStub();
});

function dump(overrides: Record<string, unknown> = {}): Record<string, unknown> {
  return {
    command_id: ID_A,
    app_id: 3,
    instance_id: 7,
    instance_name: 'shop:8080',
    requested_by: 'u-me',
    requested_by_name: 'admin',
    status: 'available',
    error_code: null,
    source_bytes: 1000,
    received_source_bytes: 1000,
    progress: null,
    stored_bytes: 250,
    sha256: 'ab'.repeat(32),
    agent_path: null,
    requested_at: '2026-12-04T10:00:00.000Z',
    upload_started_at: '2026-12-04T10:00:05.000Z',
    completed_at: '2026-12-04T10:00:09.000Z',
    expires_at: '2026-12-11T10:00:09.000Z',
    deleted_at: null,
    ...overrides,
  };
}

function open(
  role: 'operator' | 'admin',
  items: unknown[] = [],
  options: { cooldowns?: Record<string, string>; used?: number } = {},
) {
  signIn(role);
  stub.on(LIST, () => envelope([]));
  stub.on(COOLDOWNS, () => envelope({ cooldowns: options.cooldowns ?? {} }));
  stub.on(DUMPS, () =>
    envelope({
      items,
      used_bytes: options.used ?? 250,
      max_total_bytes: 10 * 1024 ** 3,
      retention_days: 7,
    }),
  );
  return render(appTree(<CommandsTab appId={3} instance={instance()} />).element);
}

describe('T-UI-093 heap dump panel', () => {
  it('T-UI-093a is shown to administrators only; operators have no heap dump button', async () => {
    open('operator');
    await screen.findByTestId('command-run-thread_dump', {}, FIND);
    expect(screen.queryByTestId('heap-dump-panel')).toBeNull();
    expect(screen.queryByTestId('command-run-heap_dump')).toBeNull();
    expect(stub.calls(DUMPS)).toHaveLength(0);
  });

  it('T-UI-093b the confirmation warns about the pause, the size and the secrets, then requests heap_dump', async () => {
    stub.on(POST, () => envelope({ command_id: ID_B, status: 'queued', ttl_s: 60 }, {}, 202));
    open('admin');
    const panel = await screen.findByTestId('heap-dump-panel', {}, FIND);
    expect(within(panel).getByTestId('heap-dump-intro')).toHaveTextContent('Eclipse MAT');
    // The generic button row has no heap dump button.
    expect(screen.queryByTestId('command-run-heap_dump')).toBeNull();
    fireEvent.click(within(panel).getByTestId('heap-dump-take'));
    const dialog = await screen.findByTestId('heap-dump-dialog');
    expect(within(dialog).getByTestId('heap-dump-warning-pause')).toHaveTextContent(
      enCommands.heapDump.warningPause,
    );
    expect(within(dialog).getByTestId('heap-dump-warning-size')).toHaveTextContent(
      enCommands.heapDump.warningSize,
    );
    expect(within(dialog).getByTestId('heap-dump-warning-secrets')).toHaveTextContent(
      'cannot be masked',
    );
    expect(stub.calls(POST)).toHaveLength(0);
    fireEvent.click(within(dialog).getByTestId('heap-dump-dialog-confirm'));
    await waitFor(() => {
      expect(stub.calls(POST)).toHaveLength(1);
    }, FIND);
    expect(stub.calls(POST)[0]?.body).toEqual({ type: 'heap_dump' });
    await waitFor(() => {
      expect(screen.queryByTestId('heap-dump-dialog')).toBeNull();
    }, FIND);
  });

  it('T-UI-093c the list shows progress, the download link, the disabled reason and the kept path as text', async () => {
    open('admin', [
      dump({ command_id: ID_C, status: 'failed', error_code: 'disabled', stored_bytes: null }),
      dump({
        command_id: ID_B,
        status: 'uploading',
        progress: 0.42,
        stored_bytes: null,
        expires_at: null,
      }),
      dump({ command_id: ID_A }),
    ]);
    const panel = await screen.findByTestId('heap-dump-panel', {}, FIND);
    await within(panel).findByTestId(`heap-dump-row-${ID_A}`, {}, FIND);
    expect(within(panel).getByTestId(`heap-dump-status-${ID_B}`)).toHaveTextContent('42%');
    expect(within(panel).getByTestId(`heap-dump-progress-${ID_B}`)).toBeInTheDocument();
    expect(within(panel).getByTestId('heap-dump-running')).toBeInTheDocument();
    expect(within(panel).getByTestId('heap-dump-take')).toBeDisabled();
    const link = within(panel).getByTestId(`heap-dump-download-${ID_A}`);
    expect(link.getAttribute('href')).toBe(`/api/v1/heap-dumps/${ID_A}/download`);
    expect(link.hasAttribute('download')).toBe(true);
    expect(within(panel).queryByTestId(`heap-dump-download-${ID_B}`)).toBeNull();
    expect(within(panel).getByTestId(`heap-dump-status-${ID_C}`)).toHaveTextContent(
      enCommands.heapDump.error.disabled,
    );
    expect(within(panel).getByTestId('heap-dump-notice-disabled')).toHaveTextContent(
      'diagnostics.heap-dump.enabled: true',
    );
  });

  it('T-UI-093d a too large dump names the path the agent kept, as text only', async () => {
    open('admin', [
      dump({ status: 'too_large', agent_path: XSS, stored_bytes: null, expires_at: null }),
    ]);
    const path = await screen.findByTestId('heap-dump-agent-path', {}, FIND);
    expect(path).toHaveTextContent(XSS);
    expect(path.hasAttribute('title')).toBe(false);
    expect(document.querySelector('img')).toBeNull();
    expect(screen.getByTestId('heap-dump-too-large')).toHaveTextContent(
      'diagnostics.heap-dump.max-bytes',
    );
  });

  it('T-UI-093e deletion asks first and sends DELETE; a cooldown or a full storage disables the button', async () => {
    const until = new Date(Date.now() + 20 * 60_000).toISOString();
    stub.on(`DELETE /api/v1/heap-dumps/${ID_A}`, () =>
      envelope(dump({ status: 'deleted', deleted_at: '2026-12-04T11:00:00.000Z' })),
    );
    open('admin', [dump()], { cooldowns: { heap_dump: until } });
    const panel = await screen.findByTestId('heap-dump-panel', {}, FIND);
    await waitFor(() => {
      expect(within(panel).getByTestId('heap-dump-take')).toBeDisabled();
    }, FIND);
    expect(within(panel).getByTestId('heap-dump-cooldown')).toBeInTheDocument();
    fireEvent.click(await within(panel).findByTestId(`heap-dump-delete-${ID_A}`, {}, FIND));
    const dialog = await screen.findByTestId('heap-dump-delete-dialog');
    expect(stub.calls(`DELETE /api/v1/heap-dumps/${ID_A}`)).toHaveLength(0);
    fireEvent.click(within(dialog).getByTestId('heap-dump-delete-confirm'));
    await waitFor(() => {
      expect(stub.calls(`DELETE /api/v1/heap-dumps/${ID_A}`)).toHaveLength(1);
    }, FIND);
  });

  it('T-UI-093f a full storage disables the button and says why', async () => {
    open('admin', [], { used: 10 * 1024 ** 3 });
    const notice = await screen.findByTestId('heap-dump-storage-full', {}, FIND);
    expect(notice).toHaveTextContent(enCommands.heapDump.storageFull);
    expect(screen.getByTestId('heap-dump-take')).toBeDisabled();
  });
});
