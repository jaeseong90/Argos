// SPDX-License-Identifier: Apache-2.0
//
// T-UI-420 (C-322, docs/25 §3, §5, SEC-131): the facility tree lists sites and rooms with the
// room state as glyph and word, the rack count and the down and warning counts, marks the current
// room and links each room; the item panel shows a mounted item's title (equipment, label, kind,
// hidden, deleted), its state, units, side, figures (warning ones marked "!") and notes, and opens
// the equipment's screen when one exists (network devices and databases; hosts have none).
// T-UI-421 (C-322, docs/25 §3.3): the facility forms check before asking the server (required,
// integer range, length, control characters), show the server's field refusal, a version conflict
// with reload and a failure, close on save, and choose the equipment to mount by search.
// T-UI-422 (C-322, docs/25 §3.4): the CSV import checks first (dry run) and shows the counts and
// every row's result with its reason, applies only after a check with something to do, refuses a
// file over 1 MB, says when the request fails, and maps every refusal reason to words (unknown
// ones too); a facility or topology write maps 409 version_conflict to a conflict and a field
// detail to a field refusal.
// Requirements (test/README.md §5): { type: 'req', description: 'C-322' }
import { fireEvent, render, screen, waitFor, within } from '@testing-library/react';
import type { ReactNode } from 'react';
import { I18nextProvider } from 'react-i18next';
import { MemoryRouter } from 'react-router';
import { beforeEach, describe, expect, it, vi } from 'vitest';

import { ApiError } from '../../api/errors';
import { untrusted } from '../../api/untrusted';
import { installDomStubs } from '../../components/testing/dom';
import { findInjectedMarkup } from '../../components/testing/xssPayloads';
import { createI18n } from '../../i18n';
import enTopology from '../../locales/en/topology.json';
import koTopology from '../../locales/ko/topology.json';

import {
  FacilityForm,
  validateForm,
  type EntityChoice,
  type FieldSpec,
  type FormOutcome,
} from './FacilityForm';
import { FacilityImport, IMPORT_MAX_BYTES, reasonKey, type ImportResult } from './FacilityImport';
import { ItemPanel, SiteTree, type TreeSite } from './FacilityParts';
import { toFormOutcome } from './outcome';
import { entity, rackItem, XSS_NAME } from './testing/fixtures';

const FIND = { timeout: 5000 };

function wrapperFor(lang: 'en' | 'ko' = 'en') {
  const i18n = createI18n(lang);
  return function Wrapper({ children }: { readonly children: ReactNode }) {
    return (
      <I18nextProvider i18n={i18n}>
        <MemoryRouter>{children}</MemoryRouter>
      </I18nextProvider>
    );
  };
}

beforeEach(() => {
  installDomStubs();
  Reflect.deleteProperty(window, '__xss');
});

const SITES: TreeSite[] = [
  {
    id: 's-1',
    name: untrusted('Seoul DC'),
    rooms: [
      {
        id: 'r-1',
        name: untrusted('Room 3'),
        health: 'down',
        racks: 12,
        down: 2,
        warning: 1,
      },
      { id: 'r-2', name: untrusted('Room 4'), health: 'ok', racks: 1, down: 0, warning: 0 },
    ],
  },
  { id: 's-2', name: untrusted('Busan DR'), rooms: [] },
];

describe('T-UI-420 facility tree and item panel', () => {
  it('T-UI-420 lists sites and rooms with state words, counts and the current room', () => {
    render(<SiteTree sites={SITES} selectedRoom="r-1" />, { wrapper: wrapperFor() });
    const sites = screen.getAllByTestId('facility-site');
    expect(sites).toHaveLength(2);
    const rooms = screen.getAllByTestId('facility-room-link');
    expect(rooms).toHaveLength(2);
    const [first, second] = rooms as [HTMLElement, HTMLElement];
    expect(first).toHaveAttribute('aria-current', 'true');
    expect(second).not.toHaveAttribute('aria-current');
    expect(first).toHaveAttribute('href', '/network/facility/rooms/r-1');
    expect(first).toHaveAttribute('data-state', 'down');
    expect(first).toHaveTextContent('Room 3');
    expect(first).toHaveTextContent('Down');
    expect(first).toHaveTextContent('12 racks');
    expect(first).toHaveTextContent('2 down');
    expect(first).toHaveTextContent('1 in warning');
    expect(second).toHaveTextContent('1 rack');
    expect(second).not.toHaveTextContent('down');
  });

  it('T-UI-420 takes another room address and site actions', () => {
    render(
      <SiteTree
        sites={SITES}
        selectedRoom={null}
        roomHref={(id) => `/network/facility?room=${id}`}
        siteActions={(site) => <button type="button">{`act-${site.id}`}</button>}
      />,
      { wrapper: wrapperFor() },
    );
    expect(screen.getAllByTestId('facility-room-link')[0]).toHaveAttribute(
      'href',
      '/network/facility?room=r-1',
    );
    expect(screen.getByRole('button', { name: 'act-s-2' })).toBeInTheDocument();
  });

  it('T-UI-420 an item with equipment: state, figures with warnings, units and the way to it', () => {
    const item = rackItem('i-1', 40, 2, {
      notes: untrusted('Uplink to the core'),
      entity: entity('501', 'core-a', {
        health: 'down',
        figures: [
          { key: 'cpu', value: 12, unit: 'percent' },
          { key: 'memory', value: 91, unit: 'percent' },
        ],
      }),
    });
    render(<ItemPanel item={item} units="U40 to U41" />, { wrapper: wrapperFor() });
    expect(screen.getByRole('heading', { level: 3 })).toHaveTextContent('core-a');
    expect(screen.getByTestId('facility-item-state')).toHaveAttribute('data-state', 'down');
    expect(screen.getByTestId('facility-item-state')).toHaveTextContent('Down');
    expect(screen.getByTestId('facility-item-units')).toHaveTextContent('U40 to U41');
    const figures = within(screen.getByTestId('facility-item-figures')).getAllByRole('listitem');
    expect(figures).toHaveLength(2);
    expect(figures.filter((f) => f.textContent.startsWith('!'))).toHaveLength(1);
    expect(screen.getByText('Uplink to the core')).toBeInTheDocument();
    expect(screen.getByTestId('facility-item-open')).toHaveAttribute(
      'href',
      '/network/devices/501',
    );
  });

  it('T-UI-420 a host has no screen to open; a database opens its screen', () => {
    const host = rackItem('i-h', 10, 1, { entity: entity('h-1', 'app-1', { kind: 'host' }) });
    const first = render(<ItemPanel item={host} units="U10" />, { wrapper: wrapperFor() });
    expect(screen.queryByTestId('facility-item-open')).toBeNull();
    first.unmount();
    const db = rackItem('i-d', 12, 1, { entity: entity('d-1', 'orders-db', { kind: 'database' }) });
    render(<ItemPanel item={db} units="U12" />, { wrapper: wrapperFor() });
    expect(screen.getByTestId('facility-item-open')).toHaveAttribute('href', '/databases/d-1');
  });

  it('T-UI-420 hidden, deleted, labelled and plain items say what they are', () => {
    const hidden = render(
      <ItemPanel
        item={rackItem('i-x', 5, 1, { hidden: true, entity: entity('9', 'secret') })}
        units="U5"
      />,
      { wrapper: wrapperFor() },
    );
    expect(screen.getByRole('heading', { level: 3 })).toHaveTextContent('Hidden');
    expect(screen.getByTestId('facility-item-hidden')).toBeInTheDocument();
    expect(screen.queryByText('secret')).toBeNull();
    expect(screen.queryByTestId('facility-item-open')).toBeNull();
    hidden.unmount();
    const deleted = render(
      <ItemPanel item={rackItem('i-y', 6, 1, { deleted: true, label: 'old-sw' })} units="U6" />,
      { wrapper: wrapperFor() },
    );
    expect(screen.getByRole('heading', { level: 3 })).toHaveTextContent('old-sw');
    expect(screen.getByTestId('facility-item-deleted')).toBeInTheDocument();
    deleted.unmount();
    const plain = render(
      <ItemPanel item={rackItem('i-z', 7, 1, { kind: 'patch_panel' })} units="U7" />,
      { wrapper: wrapperFor() },
    );
    expect(screen.getByRole('heading', { level: 3 })).toHaveTextContent('Patch panel');
    expect(screen.queryByTestId('facility-item-state')).toBeNull();
    plain.unmount();
  });

  it('T-UI-420 renders collected and typed names, labels and notes as text (SEC-131)', () => {
    const sites: TreeSite[] = [
      {
        id: 's-x',
        name: untrusted(XSS_NAME),
        rooms: [
          { id: 'r-x', name: untrusted(XSS_NAME), health: 'ok', racks: 0, down: 0, warning: 0 },
        ],
      },
    ];
    const tree = render(<SiteTree sites={sites} selectedRoom={null} />, {
      wrapper: wrapperFor(),
    });
    expect(screen.getAllByText(XSS_NAME)).toHaveLength(2);
    expect(findInjectedMarkup(tree.container)).toEqual([]);
    tree.unmount();
    const panel = render(
      <ItemPanel
        item={rackItem('i-x', 1, 1, {
          label: XSS_NAME,
          notes: untrusted(`${XSS_NAME}<script>window.__xss=1</script>`),
        })}
        units="U1"
      />,
      { wrapper: wrapperFor() },
    );
    expect(findInjectedMarkup(panel.container)).toEqual([]);
    expect(Reflect.get(window, '__xss')).toBeUndefined();
  });
});

const FIELDS: FieldSpec[] = [
  { key: 'name', kind: 'text', label: 'Name', required: true, maxChars: 8 },
  { key: 'notes', kind: 'textarea', label: 'Notes', maxChars: 20 },
  { key: 'u', kind: 'int', label: 'Units', min: 1, max: 42 },
  {
    key: 'face',
    kind: 'select',
    label: 'Side',
    options: [
      { value: 'front', label: 'Front' },
      { value: 'rear', label: 'Rear' },
    ],
  },
];

describe('T-UI-421 facility forms', () => {
  it('T-UI-421 checks required, range, length and control characters before the server', () => {
    expect(validateForm(FIELDS, { name: 'a', u: '1' })).toEqual({});
    expect(validateForm(FIELDS, { name: '  ', u: '' })).toEqual({
      name: 'required',
      u: 'required',
    });
    expect(validateForm(FIELDS, { name: 'abcdefghi', u: '43' })).toEqual({
      name: 'tooLong',
      u: 'range',
    });
    expect(validateForm(FIELDS, { name: 'ok', u: '1.5' })).toEqual({ u: 'range' });
    expect(validateForm(FIELDS, { name: 'a\u0007b', u: '2' })).toEqual({ name: 'control' });
    // New lines and tabs are allowed in a text area, not in a one-line field.
    expect(validateForm(FIELDS, { name: 'ok', u: '2', notes: 'a\nb\tc' })).toEqual({});
    expect(validateForm(FIELDS, { name: 'a\nb', u: '2' })).toEqual({ name: 'control' });
    // Length counts characters, not UTF-16 units.
    expect(validateForm(FIELDS, { name: '😀😀😀😀😀😀😀😀', u: '2' })).toEqual({});
  });

  function renderForm(onSubmit: (values: Record<string, string>) => Promise<FormOutcome>) {
    const onClose = vi.fn();
    const onReload = vi.fn();
    render(
      <FacilityForm
        open
        title="Rack"
        fields={FIELDS}
        initial={{ name: '', notes: '', u: '42', face: 'front' }}
        onSubmit={onSubmit}
        onClose={onClose}
        onReload={onReload}
        data-testid="t-form"
      />,
      { wrapper: wrapperFor() },
    );
    return { onClose, onReload };
  }

  it('T-UI-421 shows the problems on save and does not call the server', () => {
    const onSubmit = vi.fn(() => Promise.resolve<FormOutcome>({ kind: 'saved' }));
    renderForm(onSubmit);
    fireEvent.click(screen.getByTestId('t-form-save'));
    expect(onSubmit).not.toHaveBeenCalled();
    expect(screen.getByText('Required.')).toBeInTheDocument();
    const name = screen.getByTestId('t-form-name');
    expect(name).toHaveAttribute('aria-invalid', 'true');
    fireEvent.change(screen.getByTestId('t-form-u'), { target: { value: '99' } });
    expect(screen.getByText('Between 1 and 42.')).toBeInTheDocument();
  });

  it('T-UI-421 saves and closes; shows a field refusal, a conflict and a failure', async () => {
    const answers: FormOutcome[] = [
      { kind: 'field', field: 'name', reason: 'name_taken' },
      { kind: 'conflict' },
      { kind: 'failed' },
      { kind: 'saved' },
    ];
    const onSubmit = vi.fn(() => Promise.resolve(answers.shift() ?? { kind: 'saved' as const }));
    const { onClose, onReload } = renderForm(onSubmit);
    fireEvent.change(screen.getByTestId('t-form-name'), { target: { value: 'A01' } });
    fireEvent.change(screen.getByTestId('t-form-face'), { target: { value: 'rear' } });
    fireEvent.click(screen.getByTestId('t-form-save'));
    expect(
      await screen.findByText('Another one here has this name.', {}, FIND),
    ).toBeInTheDocument();
    expect(onSubmit).toHaveBeenLastCalledWith({ name: 'A01', notes: '', u: '42', face: 'rear' });
    fireEvent.click(screen.getByTestId('t-form-save'));
    const conflict = await screen.findByTestId('t-form-conflict', {}, FIND);
    expect(conflict).toHaveAttribute('role', 'alert');
    expect(onClose).not.toHaveBeenCalled();
    // Reload re-reads what is shown and closes the form (nothing was overwritten).
    fireEvent.click(within(conflict).getByRole('button', { name: 'Reload' }));
    expect(onReload).toHaveBeenCalledTimes(1);
    expect(onClose).toHaveBeenCalledTimes(1);
    fireEvent.click(screen.getByTestId('t-form-save'));
    expect(await screen.findByTestId('t-form-failed', {}, FIND)).toBeInTheDocument();
    expect(onClose).toHaveBeenCalledTimes(1);
    fireEvent.click(screen.getByTestId('t-form-save'));
    await waitFor(() => {
      expect(onClose).toHaveBeenCalledTimes(2);
    }, FIND);
  });

  it('T-UI-421 chooses the equipment by search (two characters at least) and clears it', async () => {
    const choices: EntityChoice[] = [
      {
        id: '501',
        kind: 'network_device',
        name: untrusted('core-a'),
        detail: untrusted('10.0.1.1'),
      },
      { id: 'h-1', kind: 'host', name: untrusted(XSS_NAME), detail: null },
    ];
    const search = vi.fn(() => Promise.resolve(choices));
    const onSubmit = vi.fn(() => Promise.resolve<FormOutcome>({ kind: 'saved' }));
    const fields: FieldSpec[] = [
      { key: 'entity', kind: 'entity', label: 'Equipment', required: true, search },
    ];
    render(
      <FacilityForm
        open
        title="Mount"
        fields={fields}
        initial={{ entity: '' }}
        onSubmit={onSubmit}
        onClose={() => undefined}
        data-testid="m-form"
      />,
      { wrapper: wrapperFor() },
    );
    const input = screen.getByTestId('facility-entity-search');
    fireEvent.change(input, { target: { value: 'c' } });
    fireEvent.change(input, { target: { value: 'co' } });
    const results = await screen.findByTestId('facility-entity-results', {}, FIND);
    expect(search).toHaveBeenLastCalledWith('co');
    expect(search).not.toHaveBeenCalledWith('c');
    // The choices are collected text (the form itself is a <form>: look at the results only).
    expect(findInjectedMarkup(results)).toEqual([]);
    expect(within(results).getByText(XSS_NAME)).toBeInTheDocument();
    fireEvent.click(within(results).getAllByTestId('facility-entity-choice')[0] as HTMLElement);
    expect(screen.getByTestId('facility-entity-chosen')).toHaveTextContent('core-a');
    fireEvent.click(screen.getByTestId('m-form-save'));
    await waitFor(() => {
      expect(onSubmit).toHaveBeenCalledWith({ entity: '501' });
    }, FIND);
  });

  it('T-UI-421 maps the write errors to the form outcome', () => {
    const http = (
      status: number,
      code: string,
      details: { field: string | null; reason: string }[] = [],
    ) => new ApiError({ kind: 'http', status, code, message: code, details });
    expect(toFormOutcome(http(409, 'version_conflict'))).toEqual({ kind: 'conflict' });
    expect(toFormOutcome(http(409, 'conflict', [{ field: 'name', reason: 'name_taken' }]))).toEqual(
      { kind: 'field', field: 'name', reason: 'name_taken' },
    );
    expect(
      toFormOutcome(http(400, 'invalid_request', [{ field: 'u_start', reason: 'overlap' }])),
    ).toEqual({ kind: 'field', field: 'u_start', reason: 'overlap' });
    expect(toFormOutcome(http(400, 'invalid_request', [{ field: null, reason: 'x' }]))).toEqual({
      kind: 'failed',
    });
    expect(toFormOutcome(http(500, 'internal'))).toEqual({ kind: 'failed' });
    expect(toFormOutcome(new Error('network'))).toEqual({ kind: 'failed' });
  });
});

function result(overrides: Partial<ImportResult> = {}): ImportResult {
  return {
    dryRun: true,
    rows: 3,
    created: 1,
    updated: 1,
    failed: 1,
    sitesCreated: 0,
    roomsCreated: 0,
    racksCreated: 0,
    results: [
      { line: 2, action: 'create', reason: null },
      { line: 3, action: 'update', reason: null },
      { line: 4, action: 'error', reason: 'overlap' },
    ],
    ...overrides,
  };
}

describe('T-UI-422 facility CSV import', () => {
  it('T-UI-422 checks first, shows every row with its reason, then applies', async () => {
    const onImport = vi.fn((_csv: string, dryRun: boolean) =>
      Promise.resolve(
        dryRun
          ? result()
          : result({ dryRun: false, sitesCreated: 1, roomsCreated: 1, racksCreated: 2 }),
      ),
    );
    const onClose = vi.fn();
    render(<FacilityImport open onClose={onClose} onImport={onImport} />, {
      wrapper: wrapperFor(),
    });
    expect(screen.getByTestId('facility-import-check')).toBeDisabled();
    expect(screen.getByTestId('facility-import-apply')).toBeDisabled();
    const csv =
      'site,room,rack,u_start,u_size,face,kind,entity\nSeoul,R3,A01,40,1,front,device,core-a';
    fireEvent.change(screen.getByTestId('facility-import-csv'), { target: { value: csv } });
    fireEvent.click(screen.getByTestId('facility-import-check'));
    const summary = await screen.findByTestId('facility-import-summary', {}, FIND);
    expect(onImport).toHaveBeenLastCalledWith(csv, true);
    expect(summary).toHaveTextContent('3 rows: 1 to create, 1 to update, 1 with errors.');
    const rows = screen.getAllByTestId('facility-import-row');
    expect(rows.map((r) => r.getAttribute('data-action'))).toEqual(['create', 'update', 'error']);
    expect(rows[2]).toHaveTextContent('Overlaps another item.');
    // Only rows with errors.
    fireEvent.click(screen.getByRole('checkbox'));
    expect(screen.getAllByTestId('facility-import-row')).toHaveLength(1);
    fireEvent.click(screen.getByTestId('facility-import-apply'));
    await waitFor(() => {
      expect(onImport).toHaveBeenLastCalledWith(csv, false);
    }, FIND);
    expect(
      await screen.findByText(/New: 1 sites, 1 rooms, 2 racks\./, {}, FIND),
    ).toBeInTheDocument();
    // Applying again needs a new check.
    expect(screen.getByTestId('facility-import-apply')).toBeDisabled();
    // Editing the text drops the result.
    fireEvent.change(screen.getByTestId('facility-import-csv'), { target: { value: `${csv}\n` } });
    expect(screen.queryByTestId('facility-import-result')).toBeNull();
  });

  it('T-UI-422 no apply when nothing would change; a failed request says so', async () => {
    let fail = false;
    const onImport = vi.fn(() =>
      fail
        ? Promise.reject(new Error('down'))
        : Promise.resolve(
            result({
              created: 0,
              updated: 0,
              failed: 1,
              rows: 1,
              results: [{ line: 2, action: 'error', reason: 'something_new' }],
            }),
          ),
    );
    render(<FacilityImport open onClose={() => undefined} onImport={onImport} />, {
      wrapper: wrapperFor(),
    });
    fireEvent.change(screen.getByTestId('facility-import-csv'), { target: { value: 'a,b' } });
    fireEvent.click(screen.getByTestId('facility-import-check'));
    await screen.findByTestId('facility-import-summary', {}, FIND);
    expect(screen.getByTestId('facility-import-row')).toHaveTextContent('Refused.');
    expect(screen.getByTestId('facility-import-apply')).toBeDisabled();
    fail = true;
    fireEvent.click(screen.getByTestId('facility-import-check'));
    expect(await screen.findByTestId('facility-import-problem', {}, FIND)).toHaveTextContent(
      'The file could not be checked.',
    );
  });

  it('T-UI-422 refuses text over 1 MB without asking the server', () => {
    const onImport = vi.fn(() => Promise.resolve(result()));
    render(<FacilityImport open onClose={() => undefined} onImport={onImport} />, {
      wrapper: wrapperFor(),
    });
    fireEvent.change(screen.getByTestId('facility-import-csv'), {
      target: { value: 'x'.repeat(IMPORT_MAX_BYTES + 1) },
    });
    fireEvent.click(screen.getByTestId('facility-import-check'));
    expect(screen.getByTestId('facility-import-problem')).toHaveTextContent(
      'The file is larger than 1 MB.',
    );
    expect(onImport).not.toHaveBeenCalled();
  });

  it('T-UI-422 every refusal reason has words in English and Korean', () => {
    const reasons = Object.keys(enTopology.facility.import.reasons);
    expect(reasons).toContain('unknown');
    for (const reason of reasons) {
      expect(reasonKey(reason)).toBe(reason);
    }
    expect(Object.keys(koTopology.facility.import.reasons).sort()).toEqual([...reasons].sort());
    expect(reasonKey(null)).toBe('unknown');
    expect(reasonKey('made_up')).toBe('unknown');
  });
});
