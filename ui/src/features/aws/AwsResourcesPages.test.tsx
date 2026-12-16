// SPDX-License-Identifier: Apache-2.0
//
// T-UI-752~757: Infrastructure > AWS resources (docs/27 §3.1.8 item 10, ADR-0011 C-347). The list
// shows each resource the extra CloudWatch metrics read with its namespace, resource dimension,
// AWS account, region, tags, status (open alerts, not seen for an hour) and last seen, the
// collection entity of a connection marked as such, open alerts first; search goes to the server,
// the namespace and account filters live in the URL. One resource shows its facts, tags, open
// alerts, one chart per metric name (filtered by the resource's entity tag, one line per label
// that differs) and the newest values; administrators get the link to the account settings. An
// unknown or hidden resource is not found; an empty list says how to add extra metrics. The side
// menu lists the screen only while the user sees at least one resource. Collected names, tags,
// dimensions, labels and alert groups render as text (SEC-60, SEC-141).
// Requirements (test/README.md §5): { type: 'req', description: 'C-347' }, { type: 'req', description: 'SEC-141' }, { type: 'req', description: 'SEC-60' }
import { fireEvent, screen, waitFor, within } from '@testing-library/react';
import { afterEach, beforeAll, beforeEach, describe, expect, it, vi } from 'vitest';

import {
  envelope,
  errorBody,
  installApiStub,
  uninstallApiStub,
  type ApiStub,
} from '../../../test/apiStub';
import {
  PRELOAD_TIMEOUT_MS,
  preloadRoutes,
  renderApp,
  resetShellState,
  signedIn,
} from '../../../test/renderApp';
import type { AwsResource, AwsResourceMetric } from '../../api/awsResources';
import { findInjectedMarkup, XSS_PAYLOADS, xssFired } from '../../components/testing/xssPayloads';
import enInfra from '../../locales/en/infra.json';
import { screenById } from '../../routes/screens';
import { affectedEntityPath, awsResourcePath } from '../infra/paths';

import { resourceChartSpecs } from './AwsResourcePage';
import { awsResourceStatus, resourceDimension } from './AwsResourcesPage';

// The resource page draws its charts with uPlot.
await vi.hoisted(async () => {
  (await import('../../charts/testing/uplotDom')).installUplotDom();
});

let stub: ApiStub;
const FIND = { timeout: 5000 };
const XSS = XSS_PAYLOADS[0] ?? '<img src=x onerror=alert(1)>';
const LIST = enInfra.awsResources;
const ONE = enInfra.awsResource;
const ALB_ID = '9501';
const SQS_ID = '9502';
const COLLECTION_ID = '9500';
const ALB_NAME = 'app/orders-alb/50dc6c495c0c9188';

function ago(ms: number): string {
  return new Date(Date.now() - ms).toISOString();
}

function resource(patch: Record<string, unknown> = {}): Record<string, unknown> {
  return {
    aws_account: '123456789012',
    entity_id: ALB_ID,
    identity_key: `aws:123456789012:ap-northeast-2:AWS/ApplicationELB:LoadBalancer=${ALB_NAME}`,
    last_seen: ago(120_000),
    name: ALB_NAME,
    namespace: 'AWS/ApplicationELB',
    open_alerts: 0,
    region: 'ap-northeast-2',
    tags: { Team: 'payments', env: 'prod' },
    ...patch,
  };
}

const ALB = resource({ open_alerts: 1 });
const SQS = resource({
  aws_account: '210987654321',
  entity_id: SQS_ID,
  identity_key: 'aws:210987654321:us-east-1:AWS/SQS:QueueName=orders',
  last_seen: ago(2 * 3600_000),
  name: 'orders',
  namespace: 'AWS/SQS',
  region: 'us-east-1',
  tags: {},
});
const COLLECTION = resource({
  entity_id: COLLECTION_ID,
  identity_key: 'aws:123456789012:ap-northeast-2',
  name: 'prod-aws ap-northeast-2',
  namespace: null,
  tags: {},
});

function metric(
  name: string,
  labels: Record<string, string>,
  value: number | null,
): Record<string, unknown> {
  return { name, labels, value, ts: ago(300_000) };
}

function detail(patch: Record<string, unknown> = {}): Record<string, unknown> {
  return {
    resource: ALB,
    metrics: [
      metric(
        'aws_cw_applicationelb_requestcount',
        { aws_resource: ALB_NAME, LoadBalancer: ALB_NAME },
        1200,
      ),
      metric(
        'aws_cw_applicationelb_targetresponsetime',
        { aws_resource: ALB_NAME, LoadBalancer: ALB_NAME, TargetGroup: 'tg/orders-a' },
        0.21,
      ),
      metric(
        'aws_cw_applicationelb_targetresponsetime',
        { aws_resource: ALB_NAME, LoadBalancer: ALB_NAME, TargetGroup: 'tg/orders-b' },
        0.35,
      ),
    ],
    alerts: [
      {
        event_id: 'ev-41',
        group: { aws_resource: ALB_NAME },
        rule_id: 'r-7',
        rule_name: 'ALB 5xx',
        severity: 'critical',
        since: ago(600_000),
        state: 'FIRING',
        value: 12,
      },
    ],
    ...patch,
  };
}

beforeAll(preloadRoutes, PRELOAD_TIMEOUT_MS);

beforeEach(() => {
  resetShellState();
  stub = installApiStub();
  stub.on('GET /api/v1/teams', () => envelope([]));
  stub.on('POST /api/v1/metrics/query', () => envelope({ results: [] }));
  stub.on('GET /api/v1/aws/resources', () => envelope([SQS, COLLECTION, ALB]));
  stub.on(`GET /api/v1/aws/resources/${ALB_ID}`, () => envelope(detail()));
  stub.on('GET /api/v1/hosts', () => envelope({ hosts: [], truncated: false }));
});

afterEach(() => {
  uninstallApiStub();
  Reflect.deleteProperty(window, '__xss');
});

async function open(
  path: string,
  roles: string[] = ['viewer'],
  testId = 'infra-aws-resources-page',
) {
  signedIn(stub, { roles });
  stub.on('GET /api/v1/overview/alerts', () => envelope([]));
  const app = renderApp(path);
  const page = await screen.findByTestId(testId, {}, FIND);
  return { app, page };
}

function rows(): HTMLElement[] {
  return [...document.querySelectorAll<HTMLElement>('tr[data-entity-id]')];
}

describe('T-UI-752 the AWS resource list', () => {
  it('T-UI-752 lists name, namespace, resource dimension, account, region, tags, status and last seen, open alerts first', async () => {
    const { page } = await open('/aws/resources');
    await waitFor(() => {
      expect(page).toHaveAttribute('data-state', 'ready');
    }, FIND);
    expect(rows().map((r) => r.getAttribute('data-entity-id'))).toEqual([
      ALB_ID,
      SQS_ID,
      COLLECTION_ID,
    ]);
    const [alb, sqs, collection] = rows() as [HTMLElement, HTMLElement, HTMLElement];
    expect(alb).toHaveTextContent(ALB_NAME);
    expect(alb).toHaveTextContent('AWS/ApplicationELB');
    expect(alb).toHaveTextContent('LoadBalancer');
    expect(alb).toHaveTextContent('123456789012');
    expect(alb).toHaveTextContent('ap-northeast-2');
    expect(within(alb).getByTestId('infra-aws-resource-tags')).toHaveTextContent('Team: payments');
    expect(alb).toHaveAttribute('data-status', 'alerts');
    expect(within(alb).getByTestId('infra-aws-resource-status')).toHaveTextContent(
      LIST.status.alerts_one.replace('{{count}}', '1'),
    );
    expect(within(alb).getByTestId('infra-aws-resource-link')).toHaveAttribute(
      'href',
      `/aws/resources/${ALB_ID}`,
    );
    expect(sqs).toHaveTextContent('QueueName');
    expect(sqs).toHaveAttribute('data-status', 'stale');
    expect(within(sqs).getByTestId('infra-aws-resource-status')).toHaveTextContent(
      LIST.status.stale,
    );
    expect(within(collection).getByTestId('infra-aws-resource-collection')).toHaveTextContent(
      LIST.collection,
    );
    expect(screen.getByTestId('infra-aws-resources-count')).toHaveTextContent(
      LIST.count_other.replace('{{count}}', '3'),
    );
    // A viewer has no link to the account settings.
    expect(screen.queryByTestId('infra-aws-resources-setup')).toBeNull();
  });

  it('T-UI-752 the search goes to the server; the namespace and account filters narrow the list from the URL', async () => {
    const { page, app } = await open('/aws/resources?namespace=AWS%2FSQS');
    await waitFor(() => {
      expect(page).toHaveAttribute('data-state', 'ready');
    }, FIND);
    expect(rows().map((r) => r.getAttribute('data-entity-id'))).toEqual([SQS_ID]);
    act(app, '/aws/resources?account=123456789012');
    await waitFor(() => {
      expect(rows().map((r) => r.getAttribute('data-entity-id'))).toEqual([ALB_ID, COLLECTION_ID]);
    }, FIND);
    fireEvent.change(screen.getByTestId('infra-aws-resources-search'), {
      target: { value: 'orders' },
    });
    await waitFor(() => {
      expect(stub.calls('GET /api/v1/aws/resources').at(-1)?.query.get('q')).toBe('orders');
    }, FIND);
    await waitFor(() => {
      expect(app.url()).toContain('q=orders');
    }, FIND);
  });

  it('T-UI-752 a list cut by the server says so', async () => {
    stub.on('GET /api/v1/aws/resources', () => envelope([ALB], { truncated: true }));
    const { page } = await open('/aws/resources');
    await waitFor(() => {
      expect(page).toHaveAttribute('data-state', 'ready');
    }, FIND);
    expect(screen.getByTestId('infra-aws-resources-truncated')).toBeInTheDocument();
  });
});

/** Navigates the rendered app. */
function act(app: { router: { navigate: (to: string) => Promise<void> } }, to: string): void {
  void app.router.navigate(to);
}

describe('T-UI-753 one AWS resource', () => {
  it('T-UI-753 facts, tags, open alerts, one chart per metric by its differing label, the newest values', async () => {
    const { page } = await open(`/aws/resources/${ALB_ID}`, ['viewer'], 'infra-aws-resource-page');
    await waitFor(() => {
      expect(page).toHaveAttribute('data-state', 'ready');
    }, FIND);
    expect(screen.getByRole('heading', { level: 1 })).toHaveTextContent(ALB_NAME);
    expect(screen.getByTestId('infra-aws-resource-namespace')).toHaveTextContent(
      'AWS/ApplicationELB',
    );
    expect(screen.getByTestId('infra-aws-resource-dimension')).toHaveTextContent('LoadBalancer');
    expect(screen.getByTestId('infra-aws-resource-account')).toHaveTextContent('123456789012');
    // A viewer sees the account, not the link to its settings.
    expect(screen.queryByTestId('infra-aws-resource-account-link')).toBeNull();
    expect(screen.getByTestId('infra-aws-resource-tag-card')).toHaveTextContent('Team: payments');
    const alert = screen.getByTestId('infra-aws-resource-alert');
    expect(alert).toHaveAttribute('data-severity', 'critical');
    expect(alert).toHaveTextContent('ALB 5xx');
    expect(within(alert).getByTestId('infra-aws-resource-alert-link')).toHaveAttribute(
      'href',
      '/alerts?alert=ev-41',
    );
    expect(screen.getByTestId('infra-aws-resource-back')).toHaveAttribute('href', '/aws/resources');
    expect(screen.getByTestId('infra-aws-resource-source')).toHaveTextContent(ONE.charts.source);
    await waitFor(() => {
      expect(stub.calls('POST /api/v1/metrics/query').length).toBeGreaterThan(0);
    }, FIND);
    const queries = (
      stub.calls('POST /api/v1/metrics/query')[0]?.body as {
        queries: { name: string; filters: Record<string, string[]>; group_by?: string[] }[];
      }
    ).queries;
    expect(queries.map((q) => q.name)).toEqual([
      'aws_cw_applicationelb_requestcount',
      'aws_cw_applicationelb_targetresponsetime',
    ]);
    for (const q of queries) {
      expect(q.filters).toEqual({ aws_resource: [ALB_NAME] });
    }
    expect(queries[0]?.group_by).toBeUndefined();
    expect(queries[1]?.group_by).toEqual(['TargetGroup']);
    const latest = screen.getByTestId('infra-aws-resource-latest');
    expect(within(latest).getAllByTestId('infra-aws-resource-series')).toHaveLength(3);
    expect(latest).toHaveTextContent('TargetGroup=tg/orders-b');
    expect(latest).toHaveTextContent('1,200');
  });

  it('T-UI-753 an administrator gets the link to the account settings', async () => {
    const { page } = await open(`/aws/resources/${ALB_ID}`, ['admin'], 'infra-aws-resource-page');
    await waitFor(() => {
      expect(page).toHaveAttribute('data-state', 'ready');
    }, FIND);
    expect(screen.getByTestId('infra-aws-resource-account-link')).toHaveAttribute(
      'href',
      '/admin/integrations?tab=aws',
    );
  });
});

describe('T-UI-754 empty and not found', () => {
  it('T-UI-754 an unknown or hidden resource is not found', async () => {
    stub.on('GET /api/v1/aws/resources/9999', () => errorBody(404, 'not_found'));
    const { page } = await open('/aws/resources/9999', ['viewer'], 'infra-aws-resource-page');
    await waitFor(() => {
      expect(page).toHaveAttribute('data-state', 'not_found');
    }, FIND);
    expect(screen.getByTestId('infra-aws-resource-not-found')).toHaveTextContent(
      ONE.notFound.title,
    );
  });

  it('T-UI-754 an empty list says how to add extra metrics; an administrator gets the way there', async () => {
    stub.on('GET /api/v1/aws/resources', () => envelope([]));
    const { page, app } = await open('/aws/resources', ['admin']);
    await waitFor(() => {
      expect(page).toHaveAttribute('data-state', 'empty');
    }, FIND);
    expect(screen.getByTestId('infra-aws-resources-empty')).toHaveTextContent(
      LIST.empty.description,
    );
    fireEvent.click(screen.getByTestId('infra-aws-resources-empty-setup'));
    await waitFor(() => {
      expect(app.url()).toBe('/admin/integrations?tab=aws');
    }, FIND);
  });

  it('T-UI-754 a viewer reads who adds them', async () => {
    stub.on('GET /api/v1/aws/resources', () => envelope([]));
    const { page } = await open('/aws/resources');
    await waitFor(() => {
      expect(page).toHaveAttribute('data-state', 'empty');
    }, FIND);
    expect(screen.getByTestId('infra-aws-resources-empty')).toHaveTextContent(
      LIST.empty.descriptionViewer,
    );
    expect(screen.queryByTestId('infra-aws-resources-empty-setup')).toBeNull();
  });
});

describe('T-UI-755 collected strings are text', () => {
  it('T-UI-755 names, tags, dimensions, labels and alert groups never become markup', async () => {
    const hostile = resource({
      identity_key: `aws:123456789012:ap-northeast-2:AWS/ApplicationELB:${XSS}=${XSS}`,
      name: XSS,
      namespace: 'AWS/ApplicationELB',
      tags: { [XSS]: XSS, Team: XSS },
      open_alerts: 1,
    });
    stub.on('GET /api/v1/aws/resources', () => envelope([hostile]));
    stub.on(`GET /api/v1/aws/resources/${ALB_ID}`, () =>
      envelope(
        detail({
          resource: hostile,
          metrics: [metric('aws_cw_x', { aws_resource: XSS, LoadBalancer: XSS }, 1)],
          alerts: [
            {
              event_id: 'ev-1',
              group: { [XSS]: XSS },
              rule_id: 'r-1',
              rule_name: XSS,
              severity: 'warning',
              since: ago(60_000),
              state: 'ACKED',
              value: null,
            },
          ],
        }),
      ),
    );
    const { page, app } = await open('/aws/resources');
    await waitFor(() => {
      expect(page).toHaveAttribute('data-state', 'ready');
    }, FIND);
    const row = rows()[0] as HTMLElement;
    expect(row).toHaveTextContent(XSS);
    expect(findInjectedMarkup(page)).toEqual([]);
    act(app, `/aws/resources/${ALB_ID}`);
    const one = await screen.findByTestId('infra-aws-resource-page', {}, FIND);
    await waitFor(() => {
      expect(one).toHaveAttribute('data-state', 'ready');
    }, FIND);
    expect(screen.getByTestId('infra-aws-resource-alert')).toHaveTextContent(XSS);
    expect(screen.getByTestId('infra-aws-resource-latest')).toHaveTextContent(XSS);
    // The dimension name is read from the identity up to its first "=": shown as text.
    expect(screen.getByTestId('infra-aws-resource-dimension')).toHaveTextContent('<img');
    expect(findInjectedMarkup(one)).toEqual([]);
    expect(xssFired()).toBe(false);
  });
});

describe('T-UI-756 the side menu item', () => {
  it('T-UI-756 shows "AWS resources" in the infrastructure area only while the user sees one', async () => {
    await open('/hosts', ['viewer'], 'infra-hosts-page');
    const menu = screen.getByTestId('side-menu');
    await waitFor(() => {
      expect(within(menu).getByTestId('side-menu-aws-resources')).toHaveAttribute(
        'href',
        '/aws/resources',
      );
    }, FIND);
    expect(stub.calls('GET /api/v1/aws/resources').length).toBeGreaterThan(0);
  });

  it('T-UI-756 none seen: no menu item, the route still opens', async () => {
    stub.on('GET /api/v1/aws/resources', () => envelope([]));
    const { app } = await open('/hosts', ['viewer'], 'infra-hosts-page');
    await waitFor(() => {
      expect(stub.calls('GET /api/v1/aws/resources').length).toBeGreaterThan(0);
    }, FIND);
    expect(within(screen.getByTestId('side-menu')).getByTestId('side-menu-hosts')).toBeVisible();
    expect(screen.queryByTestId('side-menu-aws-resources')).toBeNull();
    act(app, '/aws/resources');
    const page = await screen.findByTestId('infra-aws-resources-page', {}, FIND);
    await waitFor(() => {
      expect(page).toHaveAttribute('data-state', 'empty');
    }, FIND);
  });
});

describe('T-UI-757 helpers and the route', () => {
  it('T-UI-757 paths, the dimension from the identity, the status and the chart grouping', () => {
    expect(screenById('aws-resources')).toMatchObject({
      path: 'aws/resources',
      area: 'infrastructure',
      menu: true,
      menuWhen: 'awsResources',
      permission: 'view',
    });
    expect(screenById('aws-resource').menu).toBe(false);
    expect(awsResourcePath('9501')).toBe('/aws/resources/9501');
    expect(affectedEntityPath('aws_resource', '9501')).toBe('/aws/resources/9501');
    expect(resourceDimension(ALB as unknown as AwsResource)).toBe('LoadBalancer');
    expect(resourceDimension(COLLECTION as unknown as AwsResource)).toBeNull();
    expect(
      resourceDimension(
        resource({
          identity_key: 'aws:1:r:AWS/SQS',
          namespace: 'AWS/SQS',
        }) as unknown as AwsResource,
      ),
    ).toBeNull();
    const now = Date.now();
    expect(awsResourceStatus(ALB as unknown as AwsResource, now)).toBe('alerts');
    expect(awsResourceStatus(SQS as unknown as AwsResource, now)).toBe('stale');
    expect(awsResourceStatus(COLLECTION as unknown as AwsResource, now)).toBe('ok');
    const { specs, capped } = resourceChartSpecs(
      (detail().metrics as AwsResourceMetric[]).concat(
        Array.from({ length: 45 }, (_, i) => ({
          name: `aws_cw_m${String(i).padStart(2, '0')}`,
          labels: {},
          value: 1,
          ts: null,
        })) as unknown as AwsResourceMetric[],
      ),
    );
    expect(specs).toHaveLength(40);
    expect(capped).toBe(true);
    const response = specs.find((s) => s.metric === 'aws_cw_applicationelb_targetresponsetime');
    expect(response?.groupByKeys).toEqual(['TargetGroup']);
  });
});
