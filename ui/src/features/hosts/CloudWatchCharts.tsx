// SPDX-License-Identifier: Apache-2.0
//
// The CloudWatch charts of an EC2 host (docs/27 §3.1.8 item 10, ADR-0011 C-347), read by the AWS
// account connection: CPU and status checks; network bytes and packets; EBS operations, bytes and
// the burst balances; the CPU credits of a burstable (t family) instance; and, when the CloudWatch
// agent publishes them, memory, swap, disk used % and free inodes per mount path. The source label
// names the period of the instance's points (60 s with detailed monitoring, else 300 s) and that
// CloudWatch points arrive a few minutes late. A host without the Argos host agent shows them as
// its charts; a host agent host keeps its own charts first and opens these on demand (a secondary
// section, nothing asked for until opened). Charts are filtered by the host tag (`host`), at most
// ten per metrics request; a path label is collected text, drawn as a line name only.
import { useMemo, useState } from 'react';
import { useTranslation } from 'react-i18next';

import type { MetricRange } from '../../api/metrics';
import { InfraCharts, type InfraChartSpec } from '../infra/charts';

/** The CloudWatch charts of an EC2 instance, in groups of at most ten (one request each). */
export interface CloudWatchGroup {
  readonly id: 'compute' | 'ebs' | 'credits' | 'agent';
  readonly specs: readonly InfraChartSpec[];
  /** Charts without series are left out (the group says so once when none has any). */
  readonly optional: boolean;
}

type Translate = (key: string) => string;

/** The chart groups of the CloudWatch section. */
export function cloudWatchGroups(t: Translate): readonly CloudWatchGroup[] {
  return [
    {
      id: 'compute',
      optional: false,
      specs: [
        {
          id: 'cw_cpu',
          title: t('infra:host.cw.chart.cpu'),
          metric: 'aws_ec2_cpu_utilization',
          unit: 'percent',
          time: 'avg',
          space: 'avg',
        },
        {
          id: 'cw_status',
          title: t('infra:host.chart.statusCheck'),
          metric: 'aws_ec2_status_check_failed',
          unit: 'count',
          time: 'max',
          space: 'max',
        },
        {
          id: 'cw_net_in',
          title: t('infra:host.cw.chart.netIn'),
          metric: 'aws_ec2_network_in_bytes',
          unit: 'bytesPerSecond',
          time: 'avg',
          space: 'sum',
        },
        {
          id: 'cw_net_out',
          title: t('infra:host.cw.chart.netOut'),
          metric: 'aws_ec2_network_out_bytes',
          unit: 'bytesPerSecond',
          time: 'avg',
          space: 'sum',
        },
        {
          id: 'cw_packets_in',
          title: t('infra:host.cw.chart.packetsIn'),
          metric: 'aws_ec2_network_packets_in',
          unit: 'rate',
          time: 'avg',
          space: 'sum',
        },
        {
          id: 'cw_packets_out',
          title: t('infra:host.cw.chart.packetsOut'),
          metric: 'aws_ec2_network_packets_out',
          unit: 'rate',
          time: 'avg',
          space: 'sum',
        },
      ],
    },
    {
      id: 'ebs',
      optional: false,
      specs: [
        {
          id: 'cw_ebs_read_bytes',
          title: t('infra:host.cw.chart.ebsReadBytes'),
          metric: 'aws_ec2_ebs_read_bytes',
          unit: 'bytesPerSecond',
          time: 'avg',
          space: 'sum',
        },
        {
          id: 'cw_ebs_write_bytes',
          title: t('infra:host.cw.chart.ebsWriteBytes'),
          metric: 'aws_ec2_ebs_write_bytes',
          unit: 'bytesPerSecond',
          time: 'avg',
          space: 'sum',
        },
        {
          id: 'cw_ebs_read_ops',
          title: t('infra:host.cw.chart.ebsReadOps'),
          metric: 'aws_ec2_ebs_read_ops',
          unit: 'rate',
          time: 'avg',
          space: 'sum',
        },
        {
          id: 'cw_ebs_write_ops',
          title: t('infra:host.cw.chart.ebsWriteOps'),
          metric: 'aws_ec2_ebs_write_ops',
          unit: 'rate',
          time: 'avg',
          space: 'sum',
        },
        {
          id: 'cw_ebs_io_balance',
          title: t('infra:host.cw.chart.ebsIoBalance'),
          metric: 'aws_ec2_ebs_io_balance_percent',
          unit: 'percent',
          time: 'min',
          space: 'min',
        },
        {
          id: 'cw_ebs_byte_balance',
          title: t('infra:host.cw.chart.ebsByteBalance'),
          metric: 'aws_ec2_ebs_byte_balance_percent',
          unit: 'percent',
          time: 'min',
          space: 'min',
        },
      ],
    },
    {
      id: 'credits',
      optional: true,
      specs: [
        {
          id: 'cw_credit_balance',
          title: t('infra:host.cw.chart.creditBalance'),
          metric: 'aws_ec2_cpu_credit_balance',
          unit: 'count',
          time: 'min',
          space: 'min',
        },
        {
          id: 'cw_credit_usage',
          title: t('infra:host.cw.chart.creditUsage'),
          metric: 'aws_ec2_cpu_credit_usage',
          unit: 'count',
          time: 'avg',
          space: 'sum',
        },
        {
          id: 'cw_surplus_credits',
          title: t('infra:host.cw.chart.surplusCredits'),
          metric: 'aws_ec2_cpu_surplus_credit_balance',
          unit: 'count',
          time: 'max',
          space: 'max',
        },
      ],
    },
    {
      id: 'agent',
      optional: true,
      specs: [
        {
          id: 'cw_mem',
          title: t('infra:host.cw.chart.memory'),
          metric: 'aws_ec2_mem_used_percent',
          unit: 'percent',
          time: 'avg',
          space: 'max',
        },
        {
          id: 'cw_swap',
          title: t('infra:host.cw.chart.swap'),
          metric: 'aws_ec2_swap_used_percent',
          unit: 'percent',
          time: 'avg',
          space: 'max',
        },
        {
          id: 'cw_disk_used',
          title: t('infra:host.cw.chart.diskUsed'),
          metric: 'aws_ec2_disk_used_percent',
          unit: 'percent',
          groupBy: 'path',
          time: 'max',
          space: 'max',
        },
        {
          id: 'cw_inodes_free',
          title: t('infra:host.cw.chart.inodesFree'),
          metric: 'aws_ec2_disk_inodes_free',
          unit: 'count',
          groupBy: 'path',
          time: 'min',
          space: 'min',
        },
      ],
    },
  ];
}

/** Whether an instance type is of the burstable (t) family: t2, t3, t3a, t4g. */
export function isBurstable(instanceType: string | null | undefined): boolean {
  return instanceType !== null && instanceType !== undefined && /^t\d/i.test(instanceType);
}

/** The CloudWatch period of an instance in seconds (the generated type renders it as text). */
export function periodSeconds(value: unknown): 60 | 300 | null {
  const n = Number(value);
  return n === 60 || n === 300 ? n : null;
}

export function CloudWatchCharts({
  hostName,
  entityId,
  range,
  refetchMs,
  period,
  instanceType,
  secondary,
}: {
  readonly hostName: string;
  readonly entityId: string;
  readonly range: MetricRange;
  readonly refetchMs?: number;
  /** The instance's period (null while the EC2 facts are not known). */
  readonly period: 60 | 300 | null;
  /** The instance type (null while unknown): the credits group shows for the t family. */
  readonly instanceType: string | null;
  /** A host agent host: the section opens on demand below the agent's charts. */
  readonly secondary: boolean;
}) {
  const { t } = useTranslation(['common', 'infra']);
  const [open, setOpen] = useState(!secondary);
  const filters = useMemo(() => ({ host: [hostName] }), [hostName]);
  const groups = useMemo(
    () =>
      cloudWatchGroups(t as Translate).filter(
        // A known non-burstable type has no credit series; an unknown one may.
        (group) => group.id !== 'credits' || instanceType === null || isBurstable(instanceType),
      ),
    [t, instanceType],
  );
  const source =
    period === null
      ? t('infra:host.cw.sourceUnknown')
      : t('infra:host.cw.source', { period: String(period) });
  return (
    <section
      className="infra-cw"
      aria-labelledby="infra-host-cw-title"
      data-testid="infra-host-cw"
      data-secondary={String(secondary)}
      data-open={String(open)}
    >
      <div className="infra-cw__head">
        <h2 id="infra-host-cw-title" className="infra-cw__title">
          {secondary ? t('infra:host.cw.secondaryTitle') : t('infra:host.cw.title')}
        </h2>
        <span className="infra-source" data-testid="infra-host-cw-source">
          {source}
        </span>
        {secondary ? (
          <button
            type="button"
            className="control-button control-button--dense"
            aria-expanded={open}
            aria-controls="infra-host-cw-body"
            onClick={() => {
              setOpen((v) => !v);
            }}
            data-testid="infra-host-cw-toggle"
          >
            {open ? t('infra:host.cw.hide') : t('infra:host.cw.show')}
          </button>
        ) : null}
      </div>
      {secondary ? <p className="infra-muted">{t('infra:host.cw.secondaryHelp')}</p> : null}
      {open ? (
        <div id="infra-host-cw-body" className="infra-list-rows">
          {groups.map((group) => (
            <div key={group.id} data-testid={`infra-host-cw-group-${group.id}`}>
              <h3 className="infra-cw__group">{t(`infra:host.cw.group.${group.id}`)}</h3>
              <InfraCharts
                specs={group.specs}
                filters={filters}
                range={range}
                {...(refetchMs === undefined ? {} : { refetchMs })}
                syncKey={`infra-host-${entityId}`}
                hideEmpty={group.optional}
                emptyNote={t(`infra:host.cw.none.${group.id}`)}
                data-testid={`infra-host-cw-${group.id}`}
              />
            </div>
          ))}
        </div>
      ) : null}
    </section>
  );
}
