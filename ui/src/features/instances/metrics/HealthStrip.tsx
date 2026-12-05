// SPDX-License-Identifier: Apache-2.0
//
// The health strip at the top of the instance metrics tab (readability audit, functional UX,
// ADR-0010 C-283): heap against its maximum, GC pause time and the longest pause of the range,
// live threads against the peak, process CPU and the busiest connection pool, each with what it
// means in words when it needs attention (colour never alone). A tile scrolls to its chart. Pool
// names are collected labels (SafeText); a figure the instance does not report is the D-23 dash.
import type { ReactNode } from 'react';
import { useTranslation } from 'react-i18next';

import { SafeText } from '../../../components/SafeText';
import { useFormat } from '../../../i18n/format';
import { MISSING_DASH } from '../../../utils/missing';

import type { HealthTone, InstanceHealth } from './health';
import type { PanelId } from './panels';

export interface HealthStripProps {
  readonly health: InstanceHealth;
  /** Scrolls to a panel's chart (the tile names it). */
  readonly onOpenPanel: (panel: PanelId) => void;
}

interface TileProps {
  readonly id: string;
  readonly panel: PanelId;
  readonly label: string;
  readonly value: string | null;
  readonly sub: ReactNode;
  readonly tone: HealthTone;
  readonly onOpenPanel: (panel: PanelId) => void;
}

function Tile({ id, panel, label, value, sub, tone, onOpenPanel }: TileProps) {
  const { t } = useTranslation(['common', 'instance']);
  return (
    <button
      type="button"
      className={`instance-vitals__tile instance-vitals__tile--${tone}`}
      onClick={() => {
        onOpenPanel(panel);
      }}
      data-testid={`instance-health-${id}`}
      data-tone={tone}
    >
      <span className="instance-vitals__label">
        {label}
        {tone === 'warn' || tone === 'critical' ? (
          <span className="instance-vitals__tone">
            {tone === 'warn' ? t('instance:health.tone.warn') : t('instance:health.tone.critical')}
          </span>
        ) : null}
      </span>
      <span className="instance-vitals__value">{value ?? MISSING_DASH}</span>
      <span className="instance-vitals__sub">{sub}</span>
    </button>
  );
}

/** Five tiles that say whether the JVM is healthy and, if not, which figure says why. */
export function HealthStrip({ health, onOpenPanel }: HealthStripProps) {
  const { t } = useTranslation(['common', 'instance']);
  const format = useFormat();
  const { heap, gc, threads, cpu, pool } = health;
  const percent = (ratio: number | null): string | null =>
    ratio === null ? null : `${format.number(ratio * 100, ratio * 100 < 10 ? 1 : 0)}%`;

  return (
    <section
      className="instance-vitals"
      aria-label={t('instance:health.label')}
      data-testid="instance-health"
    >
      <Tile
        id="heap"
        panel="heap"
        label={t('instance:health.heap')}
        value={percent(heap.ratio) ?? (heap.used === null ? null : format.bytes(heap.used))}
        sub={
          heap.used === null
            ? t('instance:health.notReported')
            : heap.max === null
              ? t('instance:health.heapNoMax', { used: format.bytes(heap.used) })
              : t('instance:health.heapOf', {
                  used: format.bytes(heap.used),
                  max: format.bytes(heap.max),
                })
        }
        tone={heap.tone}
        onOpenPanel={onOpenPanel}
      />
      <Tile
        id="gc"
        panel="gc-pause"
        label={t('instance:health.gc')}
        value={gc.pauseMs === null ? null : format.duration(gc.pauseMs)}
        sub={
          gc.pauseMs === null
            ? t('instance:health.notReported')
            : gc.maxPauseMs === null
              ? t('instance:health.gcTotal')
              : gc.longPauses !== null && gc.longPauses > 0
                ? t('instance:health.gcLong', {
                    max: format.duration(gc.maxPauseMs),
                    count: gc.longPauses,
                  })
                : t('instance:health.gcMax', { max: format.duration(gc.maxPauseMs) })
        }
        tone={gc.tone}
        onOpenPanel={onOpenPanel}
      />
      <Tile
        id="threads"
        panel="threads"
        label={t('instance:health.threads')}
        value={threads.live === null ? null : format.number(threads.live)}
        sub={
          threads.live === null
            ? t('instance:health.notReported')
            : threads.peak === null
              ? t('instance:health.threadsLive')
              : t('instance:health.threadsPeak', { peak: format.number(threads.peak) })
        }
        tone={threads.tone}
        onOpenPanel={onOpenPanel}
      />
      <Tile
        id="cpu"
        panel="cpu"
        label={t('instance:health.cpu')}
        value={percent(cpu.ratio)}
        sub={
          cpu.ratio === null ? t('instance:health.notReported') : t('instance:health.cpuProcess')
        }
        tone={cpu.tone}
        onOpenPanel={onOpenPanel}
      />
      {pool === null ? null : (
        <Tile
          id="pool"
          panel="jdbc-pools"
          label={
            health.poolCount > 1
              ? t('instance:health.poolBusiest', { count: health.poolCount })
              : t('instance:health.pool')
          }
          value={
            pool.active === null
              ? null
              : pool.max === null
                ? format.number(pool.active)
                : t('instance:health.poolValue', {
                    active: format.number(pool.active),
                    max: format.number(pool.max),
                  })
          }
          sub={
            <span className="instance-vitals__pool">
              <SafeText value={pool.name === '' ? null : pool.name} />
              {pool.waiting === null ? null : (
                <span>{t('instance:health.poolWaiting', { count: pool.waiting })}</span>
              )}
            </span>
          }
          tone={pool.tone}
          onOpenPanel={onOpenPanel}
        />
      )}
    </section>
  );
}
