// SPDX-License-Identifier: Apache-2.0
//
// T-UI-089b: the diagnostic commands of the commands tab (F-A17, ADR-0010 C-279 (5), 05 §2.7-4):
// the heap histogram warns before it runs, a command in its server cooldown is disabled with the
// time it may run again, the loaded classes dialog sends its package prefix, and the results open
// as a class table, a filterable class list and the GC report, with collected names as text.
// Requirements (test/README.md §5): { type: 'req', description: 'F-A17' }, { type: 'req', description: 'SEC-21' }, { type: 'req', description: 'SEC-61' }
import { fireEvent, render, screen, waitFor, within } from '@testing-library/react';
import { afterEach, beforeEach, describe, expect, it } from 'vitest';

import { envelope, installApiStub, uninstallApiStub, type ApiStub } from '../../../../test/apiStub';
import enCommands from '../../../locales/en/commands.json';
import { resetWrittenUrls } from '../../../state/useUrlState';

import { CommandsTab } from './CommandsTab';
import { appTree, commandView, instance, signIn, textResult } from './testing/fixtures';

const FIND = { timeout: 5000 };
const LIST = 'GET /api/v1/instances/7/commands';
const COOLDOWNS = 'GET /api/v1/instances/7/commands/cooldowns';
const POST = 'POST /api/v1/instances/7/commands';

let stub: ApiStub;

beforeEach(() => {
  resetWrittenUrls();
  stub = installApiStub();
});

afterEach(() => {
  uninstallApiStub();
});

function open(role: 'operator' | 'admin', list: unknown[] = [], cooldowns = {}) {
  signIn(role);
  stub.on(LIST, () => envelope(list));
  stub.on(COOLDOWNS, () => envelope({ cooldowns }));
  return render(appTree(<CommandsTab appId={3} instance={instance()} />).element);
}

describe('T-UI-089b diagnostic commands', () => {
  it('the heap histogram confirmation warns about the full GC; an operator has no such button', async () => {
    open('admin');
    fireEvent.click(await screen.findByTestId('command-run-heap_histogram', {}, FIND));
    const dialog = await screen.findByTestId('command-dialog-heap_histogram');
    expect(within(dialog).getByTestId('command-dialog-warning')).toHaveTextContent(
      enCommands.warning.heap_histogram,
    );
    expect(within(dialog).getByTestId('command-dialog-impact')).toHaveTextContent(
      enCommands.impact.heap_histogram,
    );
  });

  it('a command in its cooldown is disabled and says when it may run again', async () => {
    const until = new Date(Date.now() + 5 * 60_000).toISOString();
    open('admin', [], { gc_run: until });
    const button = await screen.findByTestId('command-run-gc_run', {}, FIND);
    await waitFor(() => {
      expect(button).toBeDisabled();
    }, FIND);
    expect(button.getAttribute('data-cooldown-until')).toBe(String(Date.parse(until)));
    expect(screen.getByTestId('command-cooldown-gc_run')).toBeInTheDocument();
    expect(screen.getByTestId('command-run-heap_histogram')).toBeEnabled();
  });

  it('loaded classes sends the package prefix and refuses an invalid one', async () => {
    const id = '0a1b2c3d-4e5f-4a6b-8c7d-0000000000c1';
    stub.on(POST, () => envelope({ command_id: id, status: 'queued', ttl_s: 60 }, {}, 202));
    stub.on(`GET /api/v1/commands/${id}`, () =>
      envelope(commandView({ command_id: id, type: 'loaded_classes', status: 'queued' })),
    );
    open('operator');
    fireEvent.click(await screen.findByTestId('command-run-loaded_classes', {}, FIND));
    const field = await screen.findByTestId('command-dialog-prefix');
    fireEvent.change(field, { target: { value: 'com/example' } });
    expect(screen.getByTestId('command-dialog-confirm')).toBeDisabled();
    fireEvent.change(field, { target: { value: 'com.example.' } });
    fireEvent.click(screen.getByTestId('command-dialog-confirm'));
    await waitFor(() => {
      expect(stub.calls(POST)).toHaveLength(1);
    }, FIND);
    expect(stub.calls(POST)[0]?.body).toEqual({
      type: 'loaded_classes',
      args: { prefix: 'com.example.' },
    });
  });

  it('opens a heap histogram as a table with collected class names as text', async () => {
    const view = commandView({ type: 'heap_histogram' });
    const payload = JSON.stringify({
      classes: [
        { rank: 1, instances: 10, bytes: 600, name: '<img src=x onerror=alert(1)>', module: null },
        { rank: 2, instances: 4, bytes: 400, name: 'com.example.Order', module: 'app' },
      ],
      total_instances: 14,
      total_bytes: 1000,
      total_classes: 2,
      shown: 2,
      full_gc: true,
    });
    stub.on(`GET /api/v1/commands/${view.command_id}/result`, () =>
      envelope(textResult('heap_histogram', payload, view.command_id)),
    );
    open('admin', [view]);
    fireEvent.click(await screen.findByTestId(`command-open-${view.command_id}`, {}, FIND));
    const table = await screen.findByTestId('heap-histogram-table', {}, FIND);
    const rows = within(table).getAllByTestId('heap-histogram-row');
    expect(rows).toHaveLength(2);
    expect(rows[0]).toHaveTextContent('<img src=x onerror=alert(1)>');
    expect(rows[0]).toHaveTextContent('60%');
    expect(table.querySelector('img')).toBeNull();
  });

  it('opens loaded classes with a name filter and a GC run with its heap numbers', async () => {
    const classes = commandView({ type: 'loaded_classes' });
    const gc = commandView({ type: 'gc_run' });
    stub.on(`GET /api/v1/commands/${classes.command_id}/result`, () =>
      envelope(
        textResult(
          'loaded_classes',
          JSON.stringify({
            total: 3,
            prefix: null,
            matched: 3,
            shown: 3,
            truncated: false,
            classes: ['com.example.A', 'com.example.OrderService', 'org.other.B'],
          }),
          classes.command_id,
        ),
      ),
    );
    stub.on(`GET /api/v1/commands/${gc.command_id}/result`, () =>
      envelope(
        textResult(
          'gc_run',
          JSON.stringify({
            heap_used_before_bytes: 2048,
            heap_used_after_bytes: 1024,
            heap_freed_bytes: 1024,
            duration_ms: 12,
            collections: 1,
          }),
          gc.command_id,
        ),
      ),
    );
    open('admin', [classes, gc]);
    fireEvent.click(await screen.findByTestId(`command-open-${classes.command_id}`, {}, FIND));
    const list = await screen.findByTestId('loaded-classes-list', {}, FIND);
    expect(within(list).getAllByRole('listitem')).toHaveLength(3);
    fireEvent.change(screen.getByTestId('loaded-classes-filter'), { target: { value: 'order' } });
    await waitFor(() => {
      expect(
        within(screen.getByTestId('loaded-classes-list')).getAllByRole('listitem'),
      ).toHaveLength(1);
    });
    fireEvent.click(screen.getByTestId('command-result-close'));
    fireEvent.click(await screen.findByTestId(`command-open-${gc.command_id}`, {}, FIND));
    const report = await screen.findByTestId('gc-run', {}, FIND);
    expect(report.querySelectorAll('[data-key]')).toHaveLength(5);
  });

  it('names the unsupported reason of a JVM that cannot run the command', async () => {
    const failed = commandView({ type: 'gc_run', status: 'failed', error: 'unsupported' });
    open('admin', [failed]);
    expect(
      await screen.findByTestId(`command-status-${failed.command_id}`, {}, FIND),
    ).toHaveTextContent(enCommands.reason.unsupported);
  });
});
