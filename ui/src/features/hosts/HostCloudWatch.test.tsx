// SPDX-License-Identifier: Apache-2.0
//
// T-UI-750~751: the CloudWatch charts of an EC2 host (docs/27 §3.1.8 item 10, ADR-0011 C-347).
// An EC2 instance without the Argos host agent shows the CloudWatch charts as its charts: CPU and
// status checks, network bytes and packets, EBS operations, bytes and balances, the CPU credits of
// a t-family instance, and the CloudWatch agent's memory, swap, disk used % and free inodes per
// path only when it has points; the source label names the instance's period and the delay. A
// host agent host keeps the agent's charts first and the CloudWatch section closed below them,
// asking for nothing until opened; a known non-burstable type has no credit charts. Charts filter
// by the host tag; a path label is collected text.
// Requirements (test/README.md §5): { type: 'req', description: 'C-347' }, { type: 'req', description: 'SEC-60' }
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
import { ec2Instance, HOST_EC2, hostDetail, hostRow } from '../infra/testing/fixtures';

import { cloudWatchGroups, isBurstable, periodSeconds } from './CloudWatchCharts';

// The host page draws its charts with uPlot.
await vi.hoisted(async () => {
  (await import('../../charts/testing/uplotDom')).installUplotDom();
});

let stub: ApiStub;
const FIND = { timeout: 5000 };
const XSS = XSS_PAYLOADS[0] ?? '<img src=x onerror=alert(1)>';
const CW = enInfra.host.cw;
const TS = ['2026-12-13T09:50:00.000Z', '2026-12-13T09:55:00.000Z'];

interface Query {
  readonly id: string;
  readonly name: string;
  readonly filters?: Record<string, string[]>;
  readonly group_by?: string[];
}

/** Metrics with points: these names answer two values (one line per path for the disk metrics). */
let withPoints = new Set<string>();

function answer(queries: readonly Query[]): Record<string, unknown> {
  return {
    results: queries.map((q) => ({
      id: q.id,
      name: q.name,
      kind: null,
      unit: null,
      source: null,
      step_seconds: 300,
      series_read: 1,
      truncated: false,
      warnings: [],
      error: null,
      timestamps: TS,
      series: withPoints.has(q.name)
        ? (q.group_by ?? []).includes('path')
          ? [
              { group: { path: '/' }, values: [40, 41] },
              { group: { path: XSS }, values: [10, 11] },
            ]
          : [{ group: {}, values: [1, 2] }]
        : [],
    })),
  };
}

beforeAll(preloadRoutes, PRELOAD_TIMEOUT_MS);

beforeEach(() => {
  resetShellState();
  stub = installApiStub();
  withPoints = new Set();
  stub.on('GET /api/v1/teams', () => envelope([]));
  stub.on('POST /api/v1/metrics/query', (req) =>
    envelope(answer((req.body as { queries: Query[] }).queries)),
  );
});

afterEach(() => {
  uninstallApiStub();
  Reflect.deleteProperty(window, '__xss');
});

const EC2_ONLY = hostRow(HOST_EC2, 'ec2-batch-1', { sources: ['ec2'] });
const EC2_AGENT = hostRow(HOST_EC2, 'ec2-batch-1', { sources: ['ec2', 'host_agent'] });

async function openHost(
  detail: Record<string, unknown>,
  instance: Record<string, unknown>,
): Promise<HTMLElement> {
  stub.on(`GET /api/v1/hosts/${HOST_EC2}`, () => envelope(detail));
  stub.on(`GET /api/v1/aws/ec2/instances/${HOST_EC2}`, () => envelope(instance));
  signedIn(stub, { roles: ['viewer'] });
  stub.on('GET /api/v1/overview/alerts', () => envelope([]));
  renderApp(`/hosts/${HOST_EC2}`);
  const page = await screen.findByTestId('infra-host-page', {}, FIND);
  await waitFor(() => {
    expect(page).toHaveAttribute('data-state', 'ready');
  }, FIND);
  return page;
}

/** Every metric name asked for so far. */
function askedNames(): string[] {
  return stub
    .calls('POST /api/v1/metrics/query')
    .flatMap((call) => (call.body as { queries: Query[] }).queries.map((q) => q.name));
}

describe('T-UI-750 an EC2 host without the host agent', () => {
  it('T-UI-750 shows the CloudWatch charts with the source label, by group, filtered by the host', async () => {
    withPoints = new Set(['aws_ec2_cpu_utilization', 'aws_ec2_cpu_credit_balance']);
    await openHost(
      hostDetail(EC2_ONLY, { agent: null, filesystems: [], processes: [], nginx: [] }),
      ec2Instance(HOST_EC2, 'ec2-batch-1', { instance_type: 't3.medium', period_seconds: 60 }),
    );
    const section = await screen.findByTestId('infra-host-cw', {}, FIND);
    expect(section).toHaveAttribute('data-secondary', 'false');
    expect(screen.queryByTestId('infra-host-charts')).toBeNull();
    expect(within(section).getByTestId('infra-host-cw-source')).toHaveTextContent(
      CW.source.replace('{{period}}', '60'),
    );
    expect(section.querySelector('#infra-host-cw-title')).toHaveTextContent(CW.title);
    await waitFor(() => {
      expect(within(section).getByTestId('infra-host-cw-compute-cw_cpu')).toBeInTheDocument();
    }, FIND);
    // The compute and EBS groups, the t family's credits; the agent group says it has nothing.
    for (const group of ['compute', 'ebs', 'credits', 'agent']) {
      expect(within(section).getByTestId(`infra-host-cw-group-${group}`)).toHaveTextContent(
        CW.group[group as keyof typeof CW.group],
      );
    }
    await waitFor(() => {
      expect(within(section).getByTestId('infra-host-cw-agent-none')).toHaveTextContent(
        CW.none.agent,
      );
    }, FIND);
    expect(within(section).getByTestId('infra-host-cw-ebs-cw_ebs_read_ops')).toHaveTextContent(
      CW.chart.ebsReadOps,
    );
    // Credits: only the charts with points stay (hideEmpty).
    expect(
      within(section).getByTestId('infra-host-cw-credits-cw_credit_balance'),
    ).toBeInTheDocument();
    expect(within(section).queryByTestId('infra-host-cw-credits-cw_credit_usage')).toBeNull();
    const names = askedNames();
    for (const name of [
      'aws_ec2_cpu_utilization',
      'aws_ec2_status_check_failed',
      'aws_ec2_network_in_bytes',
      'aws_ec2_network_packets_out',
      'aws_ec2_ebs_read_ops',
      'aws_ec2_ebs_write_bytes',
      'aws_ec2_ebs_io_balance_percent',
      'aws_ec2_ebs_byte_balance_percent',
      'aws_ec2_cpu_credit_balance',
      'aws_ec2_cpu_surplus_credit_balance',
      'aws_ec2_mem_used_percent',
      'aws_ec2_swap_used_percent',
      'aws_ec2_disk_used_percent',
      'aws_ec2_disk_inodes_free',
    ]) {
      expect(names, name).toContain(name);
    }
    for (const call of stub.calls('POST /api/v1/metrics/query')) {
      const queries = (call.body as { queries: Query[] }).queries;
      expect(queries.length).toBeLessThanOrEqual(10);
      for (const q of queries) {
        expect(q.filters?.host).toEqual(['ec2-batch-1']);
      }
    }
  });

  it('T-UI-750 the CloudWatch agent charts show when the agent publishes; a path is a line name, as text', async () => {
    withPoints = new Set(['aws_ec2_mem_used_percent', 'aws_ec2_disk_used_percent']);
    await openHost(
      hostDetail(EC2_ONLY, { agent: null, filesystems: [], processes: [], nginx: [] }),
      ec2Instance(HOST_EC2, 'ec2-batch-1'),
    );
    const section = await screen.findByTestId('infra-host-cw', {}, FIND);
    const agent = within(section).getByTestId('infra-host-cw-group-agent');
    await waitFor(() => {
      expect(within(agent).getByTestId('infra-host-cw-agent-cw_mem')).toHaveTextContent(
        CW.chart.memory,
      );
    }, FIND);
    expect(within(agent).getByTestId('infra-host-cw-agent-cw_disk_used')).toHaveTextContent(
      CW.chart.diskUsed,
    );
    expect(within(agent).queryByTestId('infra-host-cw-agent-cw_swap')).toBeNull();
    const disk = stub
      .calls('POST /api/v1/metrics/query')
      .flatMap((call) => (call.body as { queries: Query[] }).queries)
      .find((q) => q.name === 'aws_ec2_disk_used_percent');
    expect(disk?.group_by).toEqual(['path']);
    // An m6i instance (from the fixture) has no credits; the period is the fixture's 300 s.
    expect(within(section).queryByTestId('infra-host-cw-group-credits')).toBeNull();
    expect(within(section).getByTestId('infra-host-cw-source')).toHaveTextContent(
      CW.source.replace('{{period}}', '300'),
    );
    expect(findInjectedMarkup(section)).toEqual([]);
    expect(xssFired()).toBe(false);
  });
});

describe('T-UI-751 an EC2 host with the host agent', () => {
  it('T-UI-751 keeps the agent charts first and opens CloudWatch on demand', async () => {
    await openHost(
      hostDetail(EC2_AGENT),
      ec2Instance(HOST_EC2, 'ec2-batch-1', { instance_type: 't3.small', period_seconds: 60 }),
    );
    const charts = await screen.findByTestId('infra-host-charts', {}, FIND);
    const section = screen.getByTestId('infra-host-cw');
    expect(section).toHaveAttribute('data-secondary', 'true');
    expect(section).toHaveAttribute('data-open', 'false');
    // The agent's charts come before the CloudWatch section.
    expect(charts.compareDocumentPosition(section) & Node.DOCUMENT_POSITION_FOLLOWING).toBeTruthy();
    expect(section.querySelector('#infra-host-cw-title')).toHaveTextContent(CW.secondaryTitle);
    expect(section).toHaveTextContent(CW.secondaryHelp);
    await waitFor(() => {
      expect(askedNames()).toContain('host_cpu_state_percent');
    }, FIND);
    expect(askedNames().filter((n) => n.startsWith('aws_ec2_'))).toEqual([]);
    const toggle = within(section).getByTestId('infra-host-cw-toggle');
    expect(toggle).toHaveAttribute('aria-expanded', 'false');
    expect(toggle).toHaveTextContent(CW.show);
    fireEvent.click(toggle);
    expect(toggle).toHaveAttribute('aria-expanded', 'true');
    expect(toggle).toHaveTextContent(CW.hide);
    await waitFor(() => {
      expect(askedNames()).toContain('aws_ec2_cpu_utilization');
    }, FIND);
    expect(within(section).getByTestId('infra-host-cw-group-credits')).toBeInTheDocument();
  });

  it('T-UI-751 the period and the t family come from the instance facts', () => {
    expect(periodSeconds(60)).toBe(60);
    expect(periodSeconds('300')).toBe(300);
    expect(periodSeconds(null)).toBeNull();
    expect(periodSeconds(120)).toBeNull();
    expect(isBurstable('t3.micro')).toBe(true);
    expect(isBurstable('t4g.large')).toBe(true);
    expect(isBurstable('m6i.large')).toBe(false);
    expect(isBurstable('trn1.2xlarge')).toBe(false);
    const groups = cloudWatchGroups((key) => key);
    expect(groups.map((g) => g.id)).toEqual(['compute', 'ebs', 'credits', 'agent']);
    for (const group of groups) {
      expect(group.specs.length).toBeLessThanOrEqual(10);
    }
  });
});
