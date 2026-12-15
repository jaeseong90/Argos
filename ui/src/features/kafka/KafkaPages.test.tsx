// SPDX-License-Identifier: Apache-2.0
//
// T-UI-610~619: the Kafka cluster list /kafka, one cluster /kafka/:entityId and one consumer group
// /kafka/:entityId/groups/:groupEntityId (docs/27 §4, ADR-0011 C-335, C-333): the state with the
// translated reason of an unreachable cluster, problems first, the state filter and the search, the
// empty state's links to registration and to AWS; one cluster's brokers (one down, linked to its
// host), topics with inflow stopped, consumer groups (stalled, inactive with lag) linked to their
// page, the MSK facts and CloudWatch charts; one group's lag per topic with the stalled topic first
// and its lag charts. Collected strings render as text; unknown ids are not found.
// T-UI-654: while the cluster does not answer, its brokers are unknown (ADR-0011 C-341 (4)).
// T-UI-710: a group's State cell holds the state only (one line, the rows have a fixed height); the
// problem (stalled, no members while lag waits) is in its own Progress column (ADR-0011 C-345 (3)).
// Requirements (test/README.md §5): { type: 'req', description: 'C-335' }, { type: 'req', description: 'C-333' }, { type: 'req', description: 'SEC-60' }, { type: 'req', description: 'C-341' }, { type: 'req', description: 'C-345' }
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
import { findInjectedMarkup, XSS_PAYLOADS, xssFired } from '../../components/testing/xssPayloads';
import enInfra from '../../locales/en/infra.json';
import {
  activeAlert,
  brokerRow,
  BROKER_ENTITY,
  CLUSTER_ID,
  CLUSTER_MSK,
  clusterDetail,
  clusterRow,
  GROUP_ID,
  groupDetail,
  groupRow,
  HOST_ROCKY,
  mskCluster,
  topicRow,
} from '../infra/testing/fixtures';

// The cluster and group pages draw their charts with uPlot.
await vi.hoisted(async () => {
  (await import('../../charts/testing/uplotDom')).installUplotDom();
});

let stub: ApiStub;
let openAlerts: Record<string, unknown>[] = [];
const FIND = { timeout: 5000 };
const XSS = XSS_PAYLOADS[0] ?? '<img src=x onerror=alert(1)>';

beforeAll(preloadRoutes, PRELOAD_TIMEOUT_MS);

beforeEach(() => {
  resetShellState();
  stub = installApiStub();
  stub.on('GET /api/v1/teams', () => envelope([]));
  stub.on('POST /api/v1/metrics/query', () => envelope({ results: [] }));
  openAlerts = [];
});

afterEach(() => {
  uninstallApiStub();
  Reflect.deleteProperty(window, '__xss');
});

/** Signs in, then answers the open alerts (signedIn answers the shell's alert panel with none). */
function signIn(roles: string[]): void {
  signedIn(stub, { roles });
  stub.on('GET /api/v1/overview/alerts', () => envelope(openAlerts));
}

const HEALTHY = clusterRow('8003', 'audit-kafka');
const UNREACHABLE = clusterRow(CLUSTER_ID, 'orders-kafka', {
  state: 'down',
  reason: 'kafka_unreachable',
  hint: 'Check the bootstrap servers and the firewall.',
  brokers_up: null,
  controller_present: null,
});
const DEGRADED = clusterRow('8004', 'billing-kafka', {
  brokers_up: 2,
  brokers_expected: 3,
  topics_inflow_stopped: 1,
});

async function openPath(path: string, testId: string, roles: string[] = ['viewer']) {
  signIn(roles);
  const app = renderApp(path);
  const page = await screen.findByTestId(testId, {}, FIND);
  return { app, page };
}

function listRow(entityId: string): HTMLElement {
  const found = document.querySelector<HTMLElement>(`tr[data-entity-id="${entityId}"]`);
  if (found === null) throw new Error(`cluster ${entityId} not shown`);
  return found;
}

function shownIds(): (string | null)[] {
  return [...document.querySelectorAll('tr[data-entity-id]')].map((r) =>
    r.getAttribute('data-entity-id'),
  );
}

describe('T-UI-610~613 Kafka cluster list', () => {
  it('T-UI-610 lists clusters, the unreachable one first with its reason, then problems; open alerts counted', async () => {
    stub.on('GET /api/v1/kafka/clusters', () =>
      envelope({ clusters: [HEALTHY, DEGRADED, UNREACHABLE], truncated: false }),
    );
    openAlerts = [activeAlert('k-1', { kafka_cluster: 'billing-kafka', topic: 'billing' })];
    const { page } = await openPath('/kafka', 'infra-kafka-page');
    await waitFor(() => {
      expect(page).toHaveAttribute('data-state', 'ready');
    }, FIND);
    expect(shownIds()).toEqual([CLUSTER_ID, '8004', '8003']);
    expect(within(listRow(CLUSTER_ID)).getByTestId('infra-kafka-reason')).toHaveTextContent(
      enInfra.reason.kafka_unreachable,
    );
    expect(listRow('8004')).toHaveAttribute('data-problem', 'true');
    expect(within(listRow('8004')).getByTestId('infra-kafka-brokers')).toHaveTextContent('2 of 3');
    expect(within(listRow('8004')).getByTestId('infra-kafka-brokers')).toHaveClass('infra-bad');
    expect(listRow('8003')).toHaveAttribute('data-problem', 'false');
    expect(within(listRow(CLUSTER_ID)).getByTestId('infra-kafka-link')).toHaveAttribute(
      'href',
      `/kafka/${CLUSTER_ID}`,
    );
    await waitFor(() => {
      expect(within(listRow('8004')).getByTestId('infra-alert-count')).toHaveTextContent('1');
    }, FIND);
  });

  it('T-UI-611 the state filter and the search keep their value in the URL', async () => {
    stub.on('GET /api/v1/kafka/clusters', () =>
      envelope({ clusters: [HEALTHY, DEGRADED, UNREACHABLE], truncated: false }),
    );
    const { app, page } = await openPath('/kafka?state=problem', 'infra-kafka-page');
    await waitFor(() => {
      expect(page).toHaveAttribute('data-state', 'ready');
    }, FIND);
    expect(shownIds()).toEqual([CLUSTER_ID, '8004']);
    fireEvent.change(screen.getByTestId('infra-kafka-search'), { target: { value: 'billing' } });
    await waitFor(() => {
      expect(shownIds()).toEqual(['8004']);
    }, FIND);
    expect(app.url()).toContain('q=billing');
    fireEvent.change(screen.getByTestId('infra-kafka-state-filter'), { target: { value: 'up' } });
    await waitFor(() => {
      expect(page).toHaveAttribute('data-state', 'ready');
      expect(shownIds()).toEqual(['8004']);
    }, FIND);
    expect(app.url()).toContain('state=up');
  });

  it('T-UI-612 with no cluster the administrator gets registration and AWS links; a viewer the explanation', async () => {
    stub.on('GET /api/v1/kafka/clusters', () => envelope({ clusters: [], truncated: false }));
    const { app, page } = await openPath('/kafka', 'infra-kafka-page', ['admin']);
    await waitFor(() => {
      expect(page).toHaveAttribute('data-state', 'empty');
    }, FIND);
    expect(screen.getByTestId('infra-kafka-empty-aws')).toBeInTheDocument();
    fireEvent.click(screen.getByTestId('infra-kafka-empty-register'));
    await waitFor(() => {
      expect(app.url()).toBe('/admin/integrations?tab=kafka');
    }, FIND);
  });

  it('T-UI-612 a viewer sees no registration action on the empty list', async () => {
    stub.on('GET /api/v1/kafka/clusters', () => envelope({ clusters: [], truncated: false }));
    const { page } = await openPath('/kafka', 'infra-kafka-page');
    await waitFor(() => {
      expect(page).toHaveAttribute('data-state', 'empty');
    }, FIND);
    expect(screen.queryByTestId('infra-kafka-empty-register')).toBeNull();
    expect(screen.getByTestId('infra-kafka-empty')).toHaveTextContent(
      enInfra.kafka.empty.descriptionViewer,
    );
  });

  it('T-UI-613 collected cluster names and environments render as text', async () => {
    stub.on('GET /api/v1/kafka/clusters', () =>
      envelope({ clusters: [clusterRow(CLUSTER_ID, XSS, { env: XSS })], truncated: false }),
    );
    const { page } = await openPath('/kafka', 'infra-kafka-page');
    await waitFor(() => {
      expect(page).toHaveAttribute('data-state', 'ready');
    }, FIND);
    expect(listRow(CLUSTER_ID)).toHaveTextContent(XSS);
    expect(findInjectedMarkup(page.querySelector('table') ?? page)).toEqual([]);
    expect(xssFired()).toBe(false);
  });
});

describe('T-UI-614~617 one Kafka cluster', () => {
  const BASE = `/api/v1/kafka/clusters/${CLUSTER_ID}`;

  async function openCluster(id: string = CLUSTER_ID, query = '') {
    const { app, page } = await openPath(`/kafka/${id}${query}`, 'infra-kafka-cluster-page');
    await waitFor(() => {
      expect(page).toHaveAttribute('data-state', 'ready');
    }, FIND);
    return { app, page };
  }

  it('T-UI-614 the reason of a cluster it cannot reach, its facts and its open alerts', async () => {
    stub.on(`GET ${BASE}`, () =>
      envelope(
        clusterDetail(UNREACHABLE, { brokers: [], topics: [], groups: [], controller_id: null }),
      ),
    );
    openAlerts = [
      activeAlert(
        'k-2',
        { kafka_cluster: 'orders-kafka' },
        { rule: { id: 'r', name: 'Kafka cluster unreachable', metric: 'kafka_up', unit: 'count' } },
      ),
    ];
    await openCluster(CLUSTER_ID, '?from=now-6h');
    expect(screen.getByRole('heading', { level: 1 })).toHaveTextContent('orders-kafka');
    expect(screen.getByTestId('infra-kafka-cluster-back')).toHaveAttribute(
      'href',
      '/kafka?from=now-6h',
    );
    const notice = screen.getByTestId('infra-kafka-cluster-reason');
    expect(notice).toHaveTextContent(enInfra.reason.kafka_unreachable);
    expect(notice).toHaveTextContent('Check the bootstrap servers and the firewall.');
    await waitFor(() => {
      expect(screen.getByTestId('infra-kafka-cluster-alerts')).toHaveTextContent(
        'Kafka cluster unreachable',
      );
    }, FIND);
  });

  it('T-UI-615 brokers (one down, one linked to its host), topics with inflow stopped, groups linked to their page', async () => {
    stub.on(`GET ${BASE}`, () =>
      envelope(
        clusterDetail(DEGRADED_DETAIL_ROW, {
          brokers: [
            brokerRow('1', { host_entity_id: HOST_ROCKY, entity_id: BROKER_ENTITY }),
            brokerRow('2', { up: false }),
            brokerRow('3'),
          ],
          topics: [
            topicRow('orders'),
            topicRow('payments', {
              watched: true,
              inflow_stopped: true,
              idle_seconds: 900,
              max_idle_seconds: 600,
              messages_in_per_sec: 0,
            }),
          ],
          groups: [
            groupRow('order-consumer'),
            groupRow('payment-consumer', { entity_id: '8102', stalled: true, lag_seconds: 900 }),
            groupRow('refund-consumer', {
              entity_id: null,
              members: 0,
              inactive_with_lag: true,
              state: 'Empty',
            }),
          ],
        }),
      ),
    );
    await openCluster();
    expect(screen.getByTestId('infra-kafka-cluster-brokers')).toHaveTextContent('2 of 3');
    expect(screen.getByTestId('infra-kafka-controller')).toHaveTextContent('1');
    const brokers = screen.getByTestId('infra-kafka-brokers');
    const down = brokers.querySelector<HTMLElement>('tr[data-broker="2"]');
    expect(down).toHaveAttribute('data-up', 'false');
    expect(within(down as HTMLElement).getByTestId('infra-kafka-broker-down')).toBeInTheDocument();
    expect(within(brokers).getByTestId('infra-kafka-broker-host')).toHaveAttribute(
      'href',
      `/hosts/${HOST_ROCKY}`,
    );
    const stopped = screen
      .getByTestId('infra-kafka-topics')
      .querySelector<HTMLElement>('tr[data-topic="payments"]');
    expect(stopped).toHaveAttribute('data-inflow-stopped', 'true');
    expect(within(stopped as HTMLElement).getByTestId('infra-kafka-topic-idle')).toHaveTextContent(
      enInfra.kafka.topic.stopped,
    );
    const groups = screen.getByTestId('infra-kafka-groups');
    const stalled = groups.querySelector<HTMLElement>('tr[data-group="payment-consumer"]');
    expect(stalled).toHaveAttribute('data-stalled', 'true');
    expect(within(stalled as HTMLElement).getByTestId('infra-kafka-group-link')).toHaveAttribute(
      'href',
      `/kafka/${CLUSTER_ID}/groups/8102`,
    );
    const inactive = groups.querySelector<HTMLElement>('tr[data-group="refund-consumer"]');
    expect(
      within(inactive as HTMLElement).getByTestId('infra-kafka-group-inactive'),
    ).toHaveTextContent(enInfra.kafka.group.inactiveWithLag);
    expect(within(inactive as HTMLElement).queryByTestId('infra-kafka-group-link')).toBeNull();
  });

  it('T-UI-710 the group State cell holds the state only (one line); the problem is in its own Progress column', async () => {
    stub.on(`GET ${BASE}`, () =>
      envelope(
        clusterDetail(DEGRADED_DETAIL_ROW, {
          groups: [
            groupRow('order-consumer'),
            groupRow('payment-consumer', { entity_id: '8102', stalled: true }),
            groupRow('refund-consumer', {
              entity_id: null,
              members: 0,
              stalled: null,
              inactive_with_lag: true,
              state: 'Empty',
            }),
            groupRow('audit-consumer', { entity_id: '8104', stalled: null }),
          ],
        }),
      ),
    );
    await openCluster();
    const groups = screen.getByTestId('infra-kafka-groups');
    const header = [...groups.querySelectorAll('th[data-column="progress"]')];
    expect(header).toHaveLength(1);
    expect(header[0]).toHaveTextContent(enInfra.kafka.group.stalledColumn);
    function cell(group: string, column: string): HTMLElement {
      const row = groups.querySelector<HTMLElement>(`tr[data-group="${group}"]`);
      const found = row?.querySelector<HTMLElement>(`td[data-column="${column}"]`);
      if (found === null || found === undefined) throw new Error(`${group} ${column} not shown`);
      return found;
    }
    const expected: [string, string, string][] = [
      ['order-consumer', 'Stable', enInfra.kafka.group.consuming],
      ['payment-consumer', 'Stable', enInfra.kafka.group.stalled],
      ['refund-consumer', 'Empty', enInfra.kafka.group.inactiveWithLag],
      ['audit-consumer', 'Stable', '—'],
    ];
    for (const [group, state, progress] of expected) {
      const stateCell = cell(group, 'state');
      expect(stateCell.textContent).toBe(state);
      expect(stateCell.querySelector('.infra-list-rows, .infra-bad')).toBeNull();
      expect(cell(group, 'progress')).toHaveTextContent(progress);
    }
    expect(
      within(cell('payment-consumer', 'progress')).getByTestId('infra-kafka-group-stalled'),
    ).toHaveClass('infra-bad');
    expect(
      within(cell('refund-consumer', 'progress')).getByTestId('infra-kafka-group-inactive'),
    ).toHaveAttribute('title', enInfra.kafka.group.inactiveWithLag);
  });

  it('T-UI-654 while the cluster does not answer its brokers are unknown with when they were last seen, not up', async () => {
    stub.on(`GET ${BASE}`, () =>
      envelope(
        clusterDetail(UNREACHABLE, {
          brokers: [brokerRow('1', { up: null }), brokerRow('2', { up: null })],
        }),
      ),
    );
    await openCluster();
    expect(screen.getByTestId('infra-kafka-cluster-brokers')).toHaveTextContent('—');
    const brokers = screen.getByTestId('infra-kafka-brokers');
    expect(within(brokers).getByTestId('infra-kafka-brokers-unknown')).toHaveTextContent(
      enInfra.kafka.broker.unknownHelp,
    );
    const first = brokers.querySelector<HTMLElement>('tr[data-broker="1"]');
    expect(first).toHaveAttribute('data-up', 'unknown');
    expect(
      within(first as HTMLElement).getByTestId('infra-kafka-broker-unknown'),
    ).toHaveTextContent(enInfra.kafka.broker.unknown);
    expect(within(brokers).queryByText(enInfra.kafka.broker.online)).toBeNull();
    expect(within(brokers).getAllByTestId('infra-kafka-broker-unknown')).toHaveLength(2);
  });

  it('T-UI-616 an MSK cluster shows the MSK facts and asks for its CloudWatch series', async () => {
    const row = clusterRow(CLUSTER_MSK, 'orders-msk', {
      sources: ['cloudwatch', 'admin_client'],
      msk_cluster_arn: 'arn:aws:kafka:ap-northeast-2:123456789012:cluster/orders-msk/uuid',
    });
    stub.on(`GET /api/v1/kafka/clusters/${CLUSTER_MSK}`, () => envelope(clusterDetail(row)));
    stub.on(`GET /api/v1/aws/msk/clusters/${CLUSTER_MSK}`, () =>
      envelope(mskCluster(CLUSTER_MSK, 'orders-msk', { state: 'MAINTENANCE' })),
    );
    await openCluster(CLUSTER_MSK);
    await waitFor(() => {
      expect(screen.getByTestId('infra-kafka-msk-state')).toHaveTextContent('MAINTENANCE');
    }, FIND);
    expect(screen.getByTestId('infra-kafka-msk')).toHaveTextContent('kafka.m5.large');
    await waitFor(() => {
      const names = stub
        .calls('POST /api/v1/metrics/query')
        .flatMap((c) => (c.body as { queries: { name: string }[] }).queries.map((q) => q.name));
      expect(names).toContain('aws_msk_cpu_user_percent');
    }, FIND);
    const msk = stub
      .calls('POST /api/v1/metrics/query')
      .flatMap(
        (c) =>
          (c.body as { queries: { name: string; filters?: Record<string, string[]> }[] }).queries,
      )
      .find((q) => q.name === 'aws_msk_cpu_user_percent');
    expect(msk?.filters?.kafka_cluster).toEqual(['orders-msk']);
  });

  it('T-UI-617 an unknown cluster is not found; collected broker, topic and group names render as text', async () => {
    const { app, page } = await openPath('/kafka/999999', 'infra-kafka-cluster-page');
    await waitFor(() => {
      expect(page).toHaveAttribute('data-state', 'not_found');
    }, FIND);
    expect(screen.getByTestId('infra-kafka-cluster-not-found')).toHaveTextContent(
      enInfra.kafka.notFound.title,
    );
    app.unmount();
    stub.on(`GET ${BASE}`, () =>
      envelope(
        clusterDetail(clusterRow(CLUSTER_ID, XSS, { reason: 'kafka_unknown_code', hint: XSS }), {
          brokers: [brokerRow(XSS, { host: XSS, rack: XSS })],
          topics: [topicRow(XSS)],
          groups: [groupRow(XSS, { state: XSS })],
        }),
      ),
    );
    const { page: detail } = await openCluster();
    expect(screen.getByRole('heading', { level: 1 })).toHaveTextContent(XSS);
    // An unknown reason code shows as the code itself.
    expect(screen.getByTestId('infra-kafka-cluster-reason')).toHaveTextContent(
      'kafka_unknown_code',
    );
    expect(findInjectedMarkup(detail)).toEqual([]);
    expect(xssFired()).toBe(false);
  });
});

const DEGRADED_DETAIL_ROW = clusterRow(CLUSTER_ID, 'orders-kafka', {
  brokers_up: 2,
  brokers_expected: 3,
  topics_inflow_stopped: 1,
  groups_stalled: 1,
  groups_inactive_with_lag: 1,
});

describe('T-UI-618~619 one consumer group', () => {
  const GROUP = `/api/v1/kafka/clusters/${CLUSTER_ID}/groups/${GROUP_ID}`;

  it('T-UI-618 lag per topic with the stalled topic first, the facts and the lag charts of the group', async () => {
    stub.on(`GET ${GROUP}`, () =>
      envelope(groupDetail({ group: groupRow('order-consumer', { stalled: true }) })),
    );
    const { page } = await openPath(
      `/kafka/${CLUSTER_ID}/groups/${GROUP_ID}?from=now-6h`,
      'infra-kafka-group-page',
    );
    await waitFor(() => {
      expect(page).toHaveAttribute('data-state', 'ready');
    }, FIND);
    expect(screen.getByRole('heading', { level: 1 })).toHaveTextContent('order-consumer');
    expect(screen.getByTestId('infra-kafka-group-back')).toHaveAttribute(
      'href',
      `/kafka/${CLUSTER_ID}?from=now-6h`,
    );
    expect(screen.getByTestId('infra-kafka-group-stalled-flag')).toBeInTheDocument();
    expect(screen.getByTestId('infra-kafka-group-members')).toHaveTextContent('3');
    expect(screen.getByTestId('infra-kafka-group-lag')).toHaveTextContent('120');
    const topics = [
      ...screen.getByTestId('infra-kafka-group-topics').querySelectorAll('tr[data-topic]'),
    ];
    expect(topics.map((r) => r.getAttribute('data-topic'))).toEqual(['refunds', 'orders']);
    expect(topics[0]).toHaveAttribute('data-stalled', 'true');
    expect(topics[0]).toHaveTextContent('≥');
    await waitFor(() => {
      expect(stub.calls('POST /api/v1/metrics/query').length).toBeGreaterThan(0);
    }, FIND);
    const queries = stub
      .calls('POST /api/v1/metrics/query')
      .flatMap(
        (c) =>
          (c.body as { queries: { name: string; filters?: Record<string, string[]> }[] }).queries,
      );
    const lag = queries.find((q) => q.name === 'kafka_consumer_lag');
    expect(lag?.filters).toEqual({
      kafka_cluster: ['orders-kafka'],
      consumer_group: ['order-consumer'],
    });
  });

  it('T-UI-619 a malformed or unknown group is not found; collected names render as text', async () => {
    const malformed = await openPath(
      `/kafka/${CLUSTER_ID}/groups/not-a-number`,
      'infra-kafka-group-page',
    );
    await waitFor(() => {
      expect(malformed.page).toHaveAttribute('data-state', 'not_found');
    }, FIND);
    expect(stub.calls(`GET ${GROUP}`)).toHaveLength(0);
    malformed.app.unmount();
    stub.on(`GET ${GROUP}`, () =>
      envelope(
        groupDetail({
          cluster_name: XSS,
          group: groupRow(XSS, { state: XSS }),
          topics: [
            {
              topic: XSS,
              partitions: 1,
              lag: 1,
              lag_max: 1,
              lag_seconds: 1,
              lag_seconds_lower_bound: false,
              stalled: null,
            },
          ],
        }),
      ),
    );
    const { page } = await openPath(
      `/kafka/${CLUSTER_ID}/groups/${GROUP_ID}`,
      'infra-kafka-group-page',
    );
    await waitFor(() => {
      expect(page).toHaveAttribute('data-state', 'ready');
    }, FIND);
    expect(screen.getByRole('heading', { level: 1 })).toHaveTextContent(XSS);
    expect(findInjectedMarkup(page)).toEqual([]);
    expect(xssFired()).toBe(false);
  });
});
