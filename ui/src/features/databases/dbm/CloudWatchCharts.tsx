// SPDX-License-Identifier: Apache-2.0
//
// CloudWatch charts of an RDS or Aurora database (docs/21 §5.4): CPU, freeable memory, disk queue
// depth and free storage from the AWS/RDS metrics Argos reads every minute into the metric store
// (`aws_rds_*`, the database's own series, filtered by its `db_instance`). Shown only when a series
// exists in the range: a self-hosted database or one without CloudWatch settings shows nothing.
import type { TFunction } from 'i18next';
import { useMemo } from 'react';
import { useTranslation } from 'react-i18next';

import {
  metricRequest,
  useMetricQuery,
  type MetricQueryRequest,
  type MetricQueryResult,
  type MetricRange,
} from '../../../api/metrics';
import type { ChartSeries } from '../../../charts/chartModel';
import { TimeSeriesChart } from '../../../charts/TimeSeriesChart';
import { Card } from '../../../components/Card';

import { DB_INSTANCE_KEY, resultOf, summedValues } from './overview';

/** The CloudWatch metrics of the charts (RdsMetric names). */
export const CLOUDWATCH_METRICS = {
  cpu: 'aws_rds_cpu_utilization',
  freeableMemory: 'aws_rds_freeable_memory_bytes',
  freeableMemoryPercent: 'aws_rds_freeable_memory_percent',
  diskQueue: 'aws_rds_disk_queue_depth',
  freeStorage: 'aws_rds_free_storage_space_bytes',
  freeStoragePercent: 'aws_rds_free_storage_space_percent',
} as const;

type MetricKey = keyof typeof CLOUDWATCH_METRICS;

/** One request: average and maximum CPU, the other metrics' averages (or minimum of free space). */
export function cloudWatchRequest(address: string, range: MetricRange): MetricQueryRequest {
  const filters = { [DB_INSTANCE_KEY]: [address] };
  const item = (id: string, name: string, time: 'avg' | 'max' | 'min') => ({
    id,
    name,
    filters,
    time_aggregation: time,
    space_aggregation: 'avg' as const,
  });
  return metricRequest(range, [
    item('cpu', CLOUDWATCH_METRICS.cpu, 'avg'),
    item('cpu_max', CLOUDWATCH_METRICS.cpu, 'max'),
    item('freeableMemory', CLOUDWATCH_METRICS.freeableMemory, 'min'),
    item('freeableMemoryPercent', CLOUDWATCH_METRICS.freeableMemoryPercent, 'min'),
    item('diskQueue', CLOUDWATCH_METRICS.diskQueue, 'avg'),
    item('freeStorage', CLOUDWATCH_METRICS.freeStorage, 'min'),
    item('freeStoragePercent', CLOUDWATCH_METRICS.freeStoragePercent, 'min'),
  ]);
}

interface CloudWatchChart {
  readonly title: string;
  readonly testId: string;
  readonly ts: number[];
  readonly series: ChartSeries[];
}

function hasValue(values: readonly (number | null)[]): boolean {
  return values.some((v) => v !== null);
}

/** The charts with data (in order: CPU, memory, disk queue, storage). */
export function cloudWatchCharts(
  results: readonly MetricQueryResult[] | undefined,
  t: TFunction<['dbm']>,
): CloudWatchChart[] {
  const s = (id: MetricKey | 'cpu_max') => summedValues(resultOf(results, id));
  const charts: CloudWatchChart[] = [];
  const cpu = s('cpu');
  const cpuMax = s('cpu_max');
  if (hasValue(cpu.values) || hasValue(cpuMax.values)) {
    charts.push({
      title: t('dbm:cloudwatch.cpu'),
      testId: 'dbm-cloudwatch-cpu',
      ts: cpu.ts.length > 0 ? cpu.ts : cpuMax.ts,
      series: [
        { key: 'avg', label: t('dbm:cloudwatch.average'), unit: 'percent', values: cpu.values },
        {
          key: 'max',
          label: t('dbm:cloudwatch.maximum'),
          unit: 'percent',
          values: cpuMax.values,
          colorToken: 'series-6',
        },
      ],
    });
  }
  const memory = s('freeableMemory');
  if (hasValue(memory.values)) {
    charts.push({
      title: t('dbm:cloudwatch.freeableMemory'),
      testId: 'dbm-cloudwatch-memory',
      ts: memory.ts,
      series: [
        {
          key: 'free',
          label: t('dbm:cloudwatch.freeableMemory'),
          unit: 'bytes',
          values: memory.values,
        },
      ],
    });
  }
  const queue = s('diskQueue');
  if (hasValue(queue.values)) {
    charts.push({
      title: t('dbm:cloudwatch.diskQueue'),
      testId: 'dbm-cloudwatch-disk-queue',
      ts: queue.ts,
      series: [
        { key: 'queue', label: t('dbm:cloudwatch.diskQueue'), unit: 'count', values: queue.values },
      ],
    });
  }
  const storage = s('freeStoragePercent');
  const storageBytes = s('freeStorage');
  if (hasValue(storage.values)) {
    charts.push({
      title: t('dbm:cloudwatch.freeStorage'),
      testId: 'dbm-cloudwatch-storage',
      ts: storage.ts,
      series: [
        {
          key: 'free',
          label: t('dbm:cloudwatch.freeStoragePercent'),
          unit: 'percent',
          values: storage.values,
        },
      ],
    });
  } else if (hasValue(storageBytes.values)) {
    charts.push({
      title: t('dbm:cloudwatch.freeStorage'),
      testId: 'dbm-cloudwatch-storage',
      ts: storageBytes.ts,
      series: [
        {
          key: 'free',
          label: t('dbm:cloudwatch.freeStorage'),
          unit: 'bytes',
          values: storageBytes.values,
        },
      ],
    });
  }
  return charts;
}

export function CloudWatchCharts({
  address,
  range,
  refetchMs = false,
}: {
  readonly address: string;
  readonly range: MetricRange;
  readonly refetchMs?: number | false;
}) {
  const { t } = useTranslation(['dbm']);
  const body = useMemo(() => cloudWatchRequest(address, range), [address, range]);
  const query = useMetricQuery(body, refetchMs === false ? undefined : refetchMs);
  const charts = useMemo(() => cloudWatchCharts(query.data?.data.results, t), [query.data, t]);
  if (charts.length === 0) {
    return null;
  }
  return (
    <div data-testid="dbm-cloudwatch">
      <p className="dbm-muted">{t('dbm:cloudwatch.hint')}</p>
      <div className="dbm-grid-2">
        {charts.map((c) => (
          <Card key={c.testId} title={c.title} compact data-testid={c.testId}>
            <TimeSeriesChart
              title={c.title}
              ts={c.ts}
              series={c.series}
              range={range}
              height={140}
            />
          </Card>
        ))}
      </div>
    </div>
  );
}
