// SPDX-License-Identifier: Apache-2.0
//
// T-UI-640~643: an incident about infrastructure (docs/27 §2.4, ADR-0011 C-337): the incident page
// names the affected entities with a link to the screen of each (host, Kafka cluster, the consumer
// group page and the broker's cluster through the `member_of` relation, network device, database)
// and the owning teams; the list marks an incident an alert opened without an application as
// infrastructure, not "all of Argos". Entity and team names are collected data: text only.
// Requirements (test/README.md §5): { type: 'req', description: 'C-337' }, { type: 'req', description: 'SEC-60' }
import { render, screen, waitFor, within } from '@testing-library/react';
import { afterEach, beforeEach, describe, expect, it } from 'vitest';

import { envelope, installApiStub, uninstallApiStub, type ApiStub } from '../../../test/apiStub';
import { findInjectedMarkup, XSS_PAYLOADS, xssFired } from '../../components/testing/xssPayloads';
import enIncidents from '../../locales/en/incidents.json';
import { useAuthStore } from '../../state/authStore';

import {
  incidentBody,
  incidentsApp,
  INCIDENT_ID,
  signIn,
  statsBody,
  summaryBody,
} from './testing/renderIncidents';

const FIND = { timeout: 5000 };
const BASE = `/api/v1/incidents/${INCIDENT_ID}`;
const XSS = XSS_PAYLOADS[0] ?? '<img src=x onerror=alert(1)>';

let stub: ApiStub;

function relation(clusterId: string): Record<string, unknown> {
  return {
    relation: 'member_of',
    direction: 'out',
    source: 'integration',
    first_seen: '2026-12-13T00:00:00.000Z',
    last_seen: '2026-12-13T09:00:00.000Z',
    entity: {
      id: clusterId,
      kind: 'kafka_cluster',
      name: 'orders-kafka',
      identity_key: 'kafka-reg:1',
      aliases: [],
      app_id: null,
      instance_id: null,
      env: 'prod',
      first_seen: '2026-12-13T00:00:00.000Z',
      last_seen: '2026-12-13T09:00:00.000Z',
      member_count: 0,
      member_of: [],
      monitored: true,
      sources: ['integration'],
      tags: {},
      teams: [],
      used_by: [],
      used_by_count: 0,
    },
  };
}

beforeEach(() => {
  stub = installApiStub();
  signIn('viewer');
  stub.on('GET /api/v1/teams', () => envelope([]));
  stub.on('GET /api/v1/incidents/commanders', () => envelope([]));
  stub.on(`GET ${BASE}/timeline`, () => envelope([]));
  stub.on('GET /api/v1/entities/8101/relations', () => envelope([relation('8001')]));
  stub.on('GET /api/v1/entities/8201/relations', () => envelope([relation('8001')]));
  stub.on('GET /api/v1/entities/8202/relations', () => envelope([]));
});

afterEach(() => {
  uninstallApiStub();
  useAuthStore.getState().setAnonymous();
  Reflect.deleteProperty(window, '__xss');
});

function itemOf(entityId: string): HTMLElement {
  const link = screen
    .getAllByTestId('incident-affected-item')
    .find((item) => item.textContent.includes(entityId));
  if (link === undefined) throw new Error(`entity ${entityId} not shown`);
  return link;
}

describe('T-UI-640~641 the affected entities of an incident', () => {
  it('T-UI-640 links every affected entity to its screen and names the teams', async () => {
    stub.on(`GET ${BASE}`, () =>
      envelope(
        incidentBody({
          source: 'alert',
          apps: [],
          restricted_apps: 0,
          teams: [{ team_id: 't-1', name: 'Payments' }],
          affected_entities: [
            { entity_id: '7001', kind: 'host', name: 'host-7001' },
            { entity_id: '8001', kind: 'kafka_cluster', name: 'cluster-8001' },
            { entity_id: '8101', kind: 'kafka_consumer_group', name: 'group-8101' },
            { entity_id: '8201', kind: 'kafka_broker', name: 'broker-8201' },
            { entity_id: '6001', kind: 'network_device', name: 'device-6001' },
            { entity_id: '5001', kind: 'database', name: 'db-5001' },
          ],
        }),
      ),
    );
    render(incidentsApp(`/incidents/${INCIDENT_ID}`).element);
    const affected = await screen.findByTestId('incident-affected', {}, FIND);
    expect(affected.parentElement).toHaveTextContent(enIncidents.affected.title);
    const link = (id: string) => within(itemOf(id)).getByTestId('incident-affected-link');
    expect(link('host-7001')).toHaveAttribute('href', '/hosts/7001');
    expect(itemOf('host-7001')).toHaveTextContent(enIncidents.affected.kind.host);
    expect(link('cluster-8001')).toHaveAttribute('href', '/kafka/8001');
    expect(link('device-6001')).toHaveAttribute('href', '/network/devices/6001');
    expect(link('db-5001')).toHaveAttribute('href', '/databases/5001');
    // A group opens its page and a broker its cluster once the member_of relation is read.
    await waitFor(() => {
      expect(link('group-8101')).toHaveAttribute('href', '/kafka/8001/groups/8101');
    }, FIND);
    await waitFor(() => {
      expect(link('broker-8201')).toHaveAttribute('href', '/kafka/8001');
    }, FIND);
    expect(screen.getByTestId('incident-teams')).toHaveTextContent('Payments');
  });

  it('T-UI-641 a member without a known cluster opens the Kafka list; names are text', async () => {
    stub.on(`GET ${BASE}`, () =>
      envelope(
        incidentBody({
          source: 'alert',
          apps: [],
          restricted_apps: 0,
          teams: [{ team_id: 't-1', name: XSS }],
          affected_entities: [
            { entity_id: '8202', kind: 'kafka_broker', name: `${XSS} 8202` },
            { entity_id: '9999', kind: 'something_new', name: `${XSS} 9999` },
          ],
        }),
      ),
    );
    render(incidentsApp(`/incidents/${INCIDENT_ID}`).element);
    const affected = await screen.findByTestId('incident-affected', {}, FIND);
    await waitFor(() => {
      expect(stub.calls('GET /api/v1/entities/8202/relations')).toHaveLength(1);
    }, FIND);
    expect(within(itemOf('8202')).getByTestId('incident-affected-link')).toHaveAttribute(
      'href',
      '/kafka',
    );
    // A kind this screen does not know: its name, no link.
    expect(within(itemOf('9999')).queryByTestId('incident-affected-link')).toBeNull();
    expect(itemOf('9999')).toHaveTextContent('something_new');
    expect(affected).toHaveTextContent(XSS);
    expect(findInjectedMarkup(affected)).toEqual([]);
    expect(findInjectedMarkup(screen.getByTestId('incident-teams'))).toEqual([]);
    expect(xssFired()).toBe(false);
  });

  it('T-UI-641 an incident with neither teams nor entities shows no affected section', async () => {
    stub.on(`GET ${BASE}`, () => envelope(incidentBody()));
    render(incidentsApp(`/incidents/${INCIDENT_ID}`).element);
    await screen.findByTestId('incident-page', {}, FIND);
    await waitFor(() => {
      expect(screen.getByRole('heading', { level: 1 })).toHaveTextContent('INC-12');
    }, FIND);
    expect(screen.queryByTestId('incident-affected')).toBeNull();
    expect(screen.queryByTestId('incident-teams')).toBeNull();
  });
});

describe('T-UI-642~643 the incident list marks infrastructure incidents', () => {
  beforeEach(() => {
    stub.on('GET /api/v1/incidents/stats', () => envelope(statsBody()));
  });

  it('T-UI-642 an alert incident without an application is about infrastructure', async () => {
    stub.on('GET /api/v1/incidents', () =>
      envelope([
        summaryBody({ source: 'alert', apps: [], restricted_apps: 0 }),
        summaryBody({
          incident_id: '5e0a0000-0000-4000-8000-000000000002',
          number: 11,
          name: 'INC-11',
          source: 'manual',
          apps: [],
          restricted_apps: 0,
        }),
      ]),
    );
    render(incidentsApp('/incidents').element);
    const list = await screen.findByTestId('incident-list', {}, FIND);
    await waitFor(() => {
      expect(within(list).getAllByTestId('incident-list-link')).toHaveLength(2);
    }, FIND);
    const infra = within(list).getAllByTestId('incident-infra');
    expect(infra).toHaveLength(1);
    expect(infra[0]).toHaveTextContent(enIncidents.list.noAppsInfra);
    expect(list).toHaveTextContent(enIncidents.list.noApps);
  });

  it('T-UI-643 an alert incident with an application keeps naming the application', async () => {
    stub.on('GET /api/v1/incidents', () => envelope([summaryBody({ source: 'alert' })]));
    render(incidentsApp('/incidents').element);
    const list = await screen.findByTestId('incident-list', {}, FIND);
    await waitFor(() => {
      expect(list).toHaveTextContent('shop');
    }, FIND);
    expect(within(list).queryByTestId('incident-infra')).toBeNull();
  });
});
