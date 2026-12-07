// SPDX-License-Identifier: Apache-2.0
//
// T-UI-130a to T-UI-131a: the Related panel of the application dashboard and the instance screen
// (docs/15 §9.2, §9.8, ADR-0011 C-295 (1), C-301): databases with the Databases area link,
// monitoring state, cluster membership and other addresses; hosts (with instance counts for an
// application); an instance's databases through its application; every state (loading, not in
// the catalog, empty lists, error with retry, truncated) and collected names rendered as text.
import { QueryClient, QueryClientProvider } from '@tanstack/react-query';
import { fireEvent, render, screen, waitFor, within } from '@testing-library/react';
import type { ReactNode } from 'react';
import { I18nextProvider } from 'react-i18next';
import { MemoryRouter } from 'react-router';
import { afterEach, beforeEach, describe, expect, it } from 'vitest';

import {
  envelope,
  errorBody,
  installApiStub,
  uninstallApiStub,
  type ApiStub,
} from '../../../test/apiStub';
import { toEntity } from '../../api/entities';
import { installDomStubs } from '../../components/testing/dom';
import { findInjectedMarkup, XSS_PAYLOADS } from '../../components/testing/xssPayloads';
import { createI18n } from '../../i18n';

import { databasesOf, hostsOf, RelatedPanel, serviceOf, type RelatedSubject } from './RelatedPanel';

/** Requirements of every titled test in this file (test/README.md §5). */
export const REQ = { type: 'req', description: 'F-S05' };
export const REQ_SEC = { type: 'req', description: 'SEC-60' };

const FIND = { timeout: 5000 };
const XSS = XSS_PAYLOADS[0] ?? '<img src=x onerror=alert(1)>';

let stub: ApiStub;

function entity(
  id: string,
  kind: 'service' | 'instance' | 'host' | 'database',
  name: string,
  extra: Record<string, unknown> = {},
): Record<string, unknown> {
  return {
    id,
    kind,
    name,
    identity_key: kind === 'database' ? `postgresql://${name}:5432` : name,
    env: 'prod',
    tags: kind === 'database' ? { db_vendor: 'postgresql' } : {},
    teams: [],
    app_id: kind === 'service' || kind === 'instance' ? 7 : null,
    instance_id: kind === 'instance' ? 70 : null,
    sources: ['agent'],
    monitored: false,
    aliases: [],
    member_of: [],
    member_count: 0,
    first_seen: '2026-12-01T00:00:00.000Z',
    last_seen: '2026-12-07T00:00:00.000Z',
    ...extra,
  };
}

function relation(rel: string, direction: 'in' | 'out', other: Record<string, unknown>) {
  return {
    relation: rel,
    direction,
    entity: other,
    source: 'agent',
    first_seen: '2026-12-01T00:00:00.000Z',
    last_seen: '2026-12-07T00:00:00.000Z',
  };
}

function renderPanel(subject: RelatedSubject) {
  const queryClient = new QueryClient({ defaultOptions: { queries: { retry: false } } });
  const wrapper = ({ children }: { readonly children: ReactNode }) => (
    <QueryClientProvider client={queryClient}>
      <I18nextProvider i18n={createI18n('en')}>
        <MemoryRouter>{children}</MemoryRouter>
      </I18nextProvider>
    </QueryClientProvider>
  );
  return render(<RelatedPanel subject={subject} />, { wrapper });
}

const SERVICE = entity('101', 'service', 'orders');
const CLUSTER = entity('301', 'database', 'orders-cluster', {
  monitored: true,
  sources: ['integration', 'discovery'],
  member_count: 2,
  aliases: [{ identity_key: 'postgresql://orders.cluster-ro.example:5432', source: 'integration' }],
});
const MEMBER = entity('302', 'database', 'orders-1', {
  member_of: [{ id: '301', name: 'orders-cluster' }],
});
const EVIL = entity('303', 'database', XSS);

beforeEach(() => {
  installDomStubs();
  stub = installApiStub();
});

afterEach(() => {
  uninstallApiStub();
});

describe('T-UI-130a the Related panel of an application (docs/15 §9.2)', () => {
  it('lists the databases it uses with link, monitoring, cluster and aliases, and its hosts', async () => {
    stub.on('GET /api/v1/entities', (request) => {
      expect(request.query.get('kind')).toBe('service');
      expect(request.query.get('app_id')).toBe('7');
      return envelope([SERVICE]);
    });
    stub.on('GET /api/v1/entities/101/relations', () =>
      envelope([
        relation('uses', 'out', CLUSTER),
        relation('uses', 'out', MEMBER),
        relation('uses', 'out', EVIL),
        relation('instance_of', 'in', entity('201', 'instance', 'a-1', { tags: { host: 'h1' } })),
        relation('instance_of', 'in', entity('202', 'instance', 'a-2', { tags: { host: 'h1' } })),
        relation('instance_of', 'in', entity('203', 'instance', 'b-1', { tags: { host: 'h2' } })),
      ]),
    );
    renderPanel({ kind: 'service', appId: 7 });
    const panel = await screen.findByTestId('related-panel', {}, FIND);
    await waitFor(() => {
      expect(panel).toHaveAttribute('data-state', 'ready');
    });
    const rows = screen.getAllByTestId('related-panel-database');
    expect(rows).toHaveLength(3);
    const cluster = rows.find((r) => r.getAttribute('data-entity-id') === '301');
    expect(cluster).toBeDefined();
    expect(cluster).toHaveAttribute('data-monitored', 'true');
    expect(
      within(cluster as HTMLElement).getByTestId('related-panel-database-link'),
    ).toHaveAttribute('href', '/databases/301');
    expect(
      within(cluster as HTMLElement).getByTestId('related-panel-database-cluster'),
    ).toHaveTextContent('Cluster · 2 instances');
    expect(
      within(cluster as HTMLElement).getByTestId('related-panel-database-aliases'),
    ).toHaveTextContent('orders.cluster-ro.example:5432');
    const member = rows.find((r) => r.getAttribute('data-entity-id') === '302');
    expect(
      within(member as HTMLElement).getByTestId('related-panel-database-member-of'),
    ).toHaveTextContent('Member of orders-cluster');
    expect(screen.getByTestId('related-panel-database-count')).toHaveTextContent('3');
    const hosts = screen.getAllByTestId('related-panel-host');
    expect(hosts.map((h) => h.textContent)).toEqual(['h12 instances', 'h21 instance']);
    expect(panel).toHaveTextContent(XSS);
    expect(findInjectedMarkup(panel)).toEqual([]);
  });

  it('says what produces each list when the catalog has the application but nothing related', async () => {
    stub.on('GET /api/v1/entities', () => envelope([SERVICE]));
    stub.on('GET /api/v1/entities/101/relations', () => envelope([]));
    renderPanel({ kind: 'service', appId: 7 });
    expect(await screen.findByTestId('related-panel-databases-empty', {}, FIND)).toHaveTextContent(
      'No database reported',
    );
    expect(screen.getByTestId('related-panel-hosts-empty')).toHaveTextContent('No host reported');
  });

  it('shows an application not in the catalog yet, also for a server without the catalog (404)', async () => {
    stub.on('GET /api/v1/entities', () => envelope([]));
    const view = renderPanel({ kind: 'service', appId: 7 });
    expect(await screen.findByTestId('related-panel-absent', {}, FIND)).toHaveTextContent(
      'Not in the entity catalog yet',
    );
    view.unmount();
    stub.on('GET /api/v1/entities', () => errorBody(404, 'not_found'));
    renderPanel({ kind: 'service', appId: 8 });
    expect(await screen.findByTestId('related-panel-absent', {}, FIND)).toBeInTheDocument();
  });

  it('shows an error with retry, then the data; and a note when the relations were cut', async () => {
    let fail = true;
    stub.on('GET /api/v1/entities', () => envelope([SERVICE]));
    stub.on('GET /api/v1/entities/101/relations', () =>
      fail
        ? errorBody(503, 'storage_unavailable')
        : envelope([relation('uses', 'out', CLUSTER)], { truncated: true }),
    );
    renderPanel({ kind: 'service', appId: 7 });
    const error = await screen.findByTestId('related-panel-error', {}, FIND);
    fail = false;
    fireEvent.click(within(error).getByRole('button', { name: /retry/i }));
    expect(await screen.findByTestId('related-panel-truncated', {}, FIND)).toHaveTextContent(
      'Only the first 1000 relations are shown.',
    );
  });

  it('treats an answer of another form as an error, never a half-rendered list', async () => {
    stub.on('GET /api/v1/entities', () => envelope([{ id: 12, kind: 'service' }]));
    renderPanel({ kind: 'service', appId: 7 });
    expect(await screen.findByTestId('related-panel-error', {}, FIND)).toBeInTheDocument();
  });
});

describe('T-UI-130b the Related panel of an instance (docs/15 §9.8)', () => {
  it('shows its host and the databases of its application', async () => {
    const instance = entity('201', 'instance', 'a-1');
    stub.on('GET /api/v1/entities', (request) => {
      expect(request.query.get('kind')).toBe('instance');
      expect(request.query.get('instance_id')).toBe('70');
      return envelope([instance]);
    });
    stub.on('GET /api/v1/entities/201/relations', () =>
      envelope([
        relation('instance_of', 'out', SERVICE),
        relation('runs_on', 'out', entity('401', 'host', 'app01.example')),
      ]),
    );
    stub.on('GET /api/v1/entities/101/relations', () =>
      envelope([relation('uses', 'out', CLUSTER), relation('instance_of', 'in', instance)]),
    );
    renderPanel({ kind: 'instance', instanceId: 70 });
    await waitFor(() => {
      expect(screen.getByTestId('related-panel')).toHaveAttribute('data-state', 'ready');
    }, FIND);
    expect(screen.getAllByTestId('related-panel-database')).toHaveLength(1);
    expect(screen.getAllByTestId('related-panel-host').map((h) => h.textContent)).toEqual([
      'app01.example',
    ]);
  });
});

describe('T-UI-131a relation helpers', () => {
  it('derives databases, hosts and the service of an instance from relations', () => {
    const rels = [
      {
        relation: 'uses',
        direction: 'out' as const,
        other: toEntity(CLUSTER as never),
        source: 'discovery',
        lastSeen: '',
      },
      {
        relation: 'uses',
        direction: 'out' as const,
        other: toEntity(CLUSTER as never),
        source: 'admin',
        lastSeen: '',
      },
      {
        relation: 'uses',
        direction: 'in' as const,
        other: toEntity(SERVICE as never),
        source: 'discovery',
        lastSeen: '',
      },
      {
        relation: 'instance_of',
        direction: 'out' as const,
        other: toEntity(SERVICE as never),
        source: 'agent',
        lastSeen: '',
      },
    ];
    expect(databasesOf(rels).map((d) => d.id)).toEqual(['301']);
    expect(serviceOf(rels)?.id).toBe('101');
    expect(hostsOf(rels, 'service')).toEqual([]);
  });
});
