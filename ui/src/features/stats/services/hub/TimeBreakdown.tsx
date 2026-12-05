// SPDX-License-Identifier: Apache-2.0
//
// "Where the time went" of the service hub (docs/15 §9.13): the average request split into SQL,
// external calls and the rest (application code and waits the API does not split further) as a
// 100 % bar with each part's time and share, from `sql_time_ratio` and `ext_time_ratio` of the
// services list. No connection wait part: the API measures none per service (ADR-0010 C-178).
// Below it the version comparison (`stats-by-version`, 05 §2.5-2 / T-ACPT-04): every version of
// the range in deploy order with its calls, p95 and error rate; the newest version shows its change
// against the one before it. A version opens the XLog of this service and version.
import { useMemo } from 'react';
import { useTranslation } from 'react-i18next';
import { useNavigate } from 'react-router';

import type { StatsBreakdown } from '../../../../api/stats';
import { COLUMN_WIDTH, DataTable, type DataTableColumn } from '../../../../components/DataTable';
import { ValueText } from '../../../../components/ValueText';
import { useFormat } from '../../../../i18n/format';
import { StatsDelta, StatsValue } from '../../common/cells';
import { linkColumn } from '../../common/columns';
import { rawValue } from '../../common/model';

import {
  compositionWidths,
  shareMs,
  type TimeComposition,
  type VersionComparison,
  type VersionRow,
} from './hubModel';

export interface TimeBreakdownProps {
  readonly composition: TimeComposition;
  readonly versions: VersionComparison;
  /**
   * Since when the deploy events are known (epoch ms): a version without a deploy since then ran
   * before it, said with that date ("Before Nov 3") rather than a relative time capped at 30 days.
   */
  readonly deploysKnownSince: number;
  /** The XLog of this service and a version. */
  readonly versionHref: (row: StatsBreakdown) => string | null;
  /** The services list row is still loading. */
  readonly loading: boolean;
}

interface Part {
  readonly key: 'sql' | 'ext' | 'rest';
  readonly label: string;
  readonly share: number | null;
}

/** A short date of the screen locale ("Nov 3", "11월 3일"). */
function shortDate(ms: number, locale: string): string {
  return new Intl.DateTimeFormat(locale, { month: 'short', day: 'numeric' }).format(ms);
}

export function TimeBreakdown({
  composition,
  versions,
  deploysKnownSince,
  versionHref,
  loading,
}: TimeBreakdownProps) {
  const { t } = useTranslation(['common', 'stats']);
  const format = useFormat();
  const navigate = useNavigate();
  const widths = compositionWidths(composition);
  const parts: readonly Part[] = [
    { key: 'sql', label: t('stats:hub.time.sql'), share: composition.sql },
    { key: 'ext', label: t('stats:hub.time.ext'), share: composition.ext },
    { key: 'rest', label: t('stats:hub.time.restLong'), share: composition.rest },
  ];
  const change = versions.change;
  const columns = useMemo<DataTableColumn<VersionRow>[]>(
    () => [
      linkColumn<VersionRow>({
        id: 'name',
        header: t('stats:columns.version'),
        value: (row) => row.row.name ?? row.row.id,
        href: (row) => versionHref(row.row),
        onNavigate: (path) => {
          void navigate(path);
        },
        mono: true,
        maxLines: 1,
        hideable: false,
        // Versions are short; the column grows with the card.
        width: 96,
        grow: 1,
      }),
      {
        id: 'deployed',
        header: t('stats:hub.versions.deployed'),
        value: (row) =>
          row.deployedAt === null
            ? t('stats:hub.versions.beforeDate', {
                date: shortDate(deploysKnownSince, format.locale),
              })
            : format.dateTime(row.deployedAt),
        // Local times: the header names the zone (audit X-06).
        timeZone: true,
        width: COLUMN_WIDTH.datetime,
      },
      {
        id: 'count',
        header: t('stats:columns.countRequests'),
        kind: 'count',
        value: (row) => row.row.count,
        width: COLUMN_WIDTH.number,
        render: (row) => <StatsValue value={row.row.count} unit="count" />,
      },
      {
        id: 'p95_ms',
        header: t('stats:columns.p95_ms'),
        kind: 'ms',
        value: (row) => row.row.p95_ms,
        // The change of the newest version sits in the fixed change slot (≥ 136 px).
        width: COLUMN_WIDTH.numberWithDelta,
        render: (row) => (
          <>
            <StatsValue value={row.row.p95_ms} unit="ms" />
            {row.newest && change !== null && change.p95 !== null ? (
              <StatsDelta
                field="p95_ms"
                value={change.p95}
                current={row.row.p95_ms}
                unit="ms"
                mode="relative"
                goodWhen="down"
              />
            ) : null}
          </>
        ),
      },
      {
        id: 'error_rate',
        header: t('stats:columns.error_rate'),
        kind: 'ratio',
        value: (row) => row.errorRate,
        width: COLUMN_WIDTH.numberWithDelta,
        render: (row) => (
          <>
            <StatsValue value={row.errorRate} unit="ratio" />
            {row.newest && change !== null && change.errorRate !== null ? (
              <StatsDelta
                field="error_rate"
                value={change.errorRate}
                current={row.errorRate}
                unit="ratio"
                mode="points"
                goodWhen="down"
              />
            ) : null}
          </>
        ),
      },
    ],
    [t, format, navigate, versionHref, change, deploysKnownSince],
  );
  return (
    <section
      className="hub-card"
      aria-labelledby="service-hub-time-title"
      data-testid="service-hub-time"
    >
      <div className="hub-card__head">
        <h2 id="service-hub-time-title" className="hub-card__title">
          {t('stats:hub.time.title')}
        </h2>
        <p
          className="hub-card__subtitle"
          data-testid="service-hub-time-avg"
          data-value={rawValue(composition.avgMs)}
        >
          {composition.avgMs === null
            ? t('stats:hub.time.avgUnknown')
            : t('stats:hub.time.avg', { value: format.duration(composition.avgMs) })}
        </p>
      </div>
      {loading ? (
        <span className="hub-skeleton__bar hub-skeleton__bar--row" aria-hidden="true" />
      ) : composition.sql === null || composition.ext === null ? (
        <p className="hub-notice" data-testid="service-hub-time-unknown">
          {t('stats:hub.time.unknown')}
        </p>
      ) : (
        <>
          <div
            className="hub-stack hub-stack--large"
            role="img"
            aria-label={t('stats:hub.time.barLabel', {
              sql: format.number(composition.sql * 100, 1),
              ext: format.number(composition.ext * 100, 1),
              rest: format.number((composition.rest ?? 0) * 100, 1),
            })}
            data-testid="service-hub-time-bar"
          >
            <span
              className="hub-stack__part hub-color--sql"
              style={{ width: `${String(widths.sql)}%` }}
            />
            <span
              className="hub-stack__part hub-color--ext"
              style={{ width: `${String(widths.ext)}%` }}
            />
            <span
              className="hub-stack__part hub-color--rest"
              style={{ width: `${String(widths.rest)}%` }}
            />
          </div>
          {composition.overlap ? (
            <p className="hub-notice" data-testid="service-hub-time-overlap">
              {t('stats:hub.time.overlap')}
            </p>
          ) : null}
        </>
      )}
      <dl className="hub-breakdown">
        {parts.map((part) => (
          <div
            key={part.key}
            className="hub-breakdown__item"
            data-testid={`service-hub-time-${part.key}`}
          >
            <dt>
              <span
                className={`hub-swatch hub-swatch--block hub-color--${part.key}`}
                aria-hidden="true"
              />
              {part.label}
            </dt>
            <dd>
              <span
                className="hub-breakdown__ms"
                data-value={rawValue(shareMs(part.share, composition.avgMs))}
              >
                <ValueText value={shareMs(part.share, composition.avgMs)} unit="ms" />
              </span>
              <span className="hub-breakdown__share" data-value={rawValue(part.share)}>
                <ValueText value={part.share} unit="ratio" />
              </span>
            </dd>
          </div>
        ))}
      </dl>
      <div className="hub-versions">
        <div className="hub-card__head">
          <h3 className="hub-versions__title">{t('stats:hub.versions.title')}</h3>
          <p className="hub-card__subtitle">{t('stats:hub.versions.subtitle')}</p>
        </div>
        <DataTable
          tableId="stats-by-version"
          caption={t('stats:hub.versions.title')}
          columns={columns}
          rows={versions.rows}
          rowKey={(row) => row.row.id}
          dataComplete
          density="dense"
          rowAttributes={(row) => ({ 'data-newest': row.newest ? 'true' : undefined })}
          empty={{ title: t('stats:breakdown.empty') }}
        />
      </div>
    </section>
  );
}
