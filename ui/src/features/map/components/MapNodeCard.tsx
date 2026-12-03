// SPDX-License-Identifier: Apache-2.0
//
// One node of the application map (docs/15 §9.15, §13.1): an application card (status pill with
// dot and label, name, environment, TPS, p95, error rate; DOWN, WARN and STALE cards take the faint
// tone of their status on border and background, no side band), a database (cylinder, JDBC target,
// SQL time) or an external host (globe, host, calls per minute, "Not instrumented"). Collected
// names render through SafeText only (SEC-60). A button for the keyboard (Tab, Enter, Space) and a
// drag handle for the pointer; the canvas handles both.
import type { KeyboardEvent, PointerEvent } from 'react';
import { useTranslation } from 'react-i18next';

import { SafeText } from '../../../components/SafeText';
import { formatDuration, formatNumber, formatPercent, formatRate } from '../../../utils/format';
import { MISSING_DASH } from '../../../utils/missing';
import type { AppMapNode } from '../data/mapApi';
import type { Box } from '../model/mapModel';

import { MapNodeIcon, StatusPill } from './MapParts';

export interface MapNodeCardProps {
  readonly node: AppMapNode;
  readonly box: Box;
  /** Id of the element that names the node (edges refer to it). */
  readonly labelId: string;
  readonly center: boolean;
  readonly selected: boolean;
  readonly dimmed: boolean;
  readonly onPointerDown: (event: PointerEvent<HTMLDivElement>) => void;
  readonly onPointerMove: (event: PointerEvent<HTMLDivElement>) => void;
  readonly onPointerUp: (event: PointerEvent<HTMLDivElement>) => void;
  readonly onKeyDown: (event: KeyboardEvent<HTMLDivElement>) => void;
}

function statusClass(status: AppMapNode['status']): string {
  switch (status) {
    case 'DOWN':
      return ' map-node--down';
    case 'WARN':
      return ' map-node--warn';
    case 'STALE':
      return ' map-node--stale';
    default:
      return '';
  }
}

export function MapNodeCard({
  node,
  box,
  labelId,
  center,
  selected,
  dimmed,
  onPointerDown,
  onPointerMove,
  onPointerUp,
  onKeyDown,
}: MapNodeCardProps) {
  const { t, i18n } = useTranslation(['map', 'common']);
  const locale = i18n.resolvedLanguage ?? 'en';
  const classes =
    `map-node map-node--${node.type}` +
    (node.type === 'app' ? statusClass(node.status) : '') +
    (center ? ' map-node--center' : '') +
    (selected ? ' map-node--selected' : '') +
    (dimmed ? ' map-node--dimmed' : '');
  const statusLabel =
    node.status === null
      ? t('common:component.status.unknown')
      : t(
          `common:component.status.${node.status.toLowerCase() as 'up' | 'warn' | 'stale' | 'down'}`,
        );
  const ariaType =
    node.type === 'app'
      ? t('map:node.aria.app', { status: statusLabel })
      : node.type === 'db'
        ? t('map:node.aria.db')
        : t('map:node.aria.external');

  return (
    <div
      className={classes}
      // React sets style through the CSSOM, which CSP style-src allows (docs/16 §9.9).
      style={{ left: box.x, top: box.y, width: box.width, height: box.height }}
      role="button"
      tabIndex={0}
      aria-pressed={selected}
      aria-labelledby={labelId}
      aria-describedby={`${labelId}-type`}
      data-testid="map-node"
      data-node={node.id}
      data-type={node.type}
      data-status={node.status ?? undefined}
      data-center={center || undefined}
      onPointerDown={onPointerDown}
      onPointerMove={onPointerMove}
      onPointerUp={onPointerUp}
      onKeyDown={onKeyDown}
    >
      <span id={`${labelId}-type`} className="visually-hidden">
        {ariaType}
      </span>
      {node.type === 'app' ? (
        <>
          <div className="map-node__head">
            <StatusPill status={node.status} label={statusLabel} />
            {center ? <span className="map-node__center">{t('map:node.centre')}</span> : null}
          </div>
          <div className="map-node__name" id={labelId}>
            <SafeText value={node.name} />
          </div>
          <div className="map-node__env">
            <SafeText value={node.env} />
          </div>
          <dl className="map-node__metrics">
            <div>
              <dt>{t('map:metric.tps')}</dt>
              <dd>{node.tps === null ? MISSING_DASH : formatRate(node.tps, locale)}</dd>
            </div>
            <div>
              <dt>{t('map:metric.p95')}</dt>
              <dd>{node.p95_ms === null ? MISSING_DASH : formatDuration(node.p95_ms, locale)}</dd>
            </div>
            <div>
              <dt>{t('map:metric.errorRate')}</dt>
              <dd
                className={
                  node.error_rate !== null && node.error_rate >= 0.05
                    ? 'map-node__value--bad'
                    : undefined
                }
              >
                {node.error_rate === null ? MISSING_DASH : formatPercent(node.error_rate, locale)}
              </dd>
            </div>
          </dl>
        </>
      ) : (
        <div className="map-node__row">
          <MapNodeIcon type={node.type} />
          <div className="map-node__body">
            <div className="map-node__name map-node__name--mono" id={labelId}>
              <SafeText value={node.name} mono />
            </div>
            <div className="map-node__sub">
              {node.type === 'db' ? (
                <>
                  <span className="map-node__sub-label">{t('map:metric.sqlTime')}</span>{' '}
                  <span className="map-node__sub-value">
                    {node.sql_time_ms === null
                      ? MISSING_DASH
                      : formatDuration(node.sql_time_ms, locale)}
                  </span>
                </>
              ) : (
                <>
                  <span className="map-node__sub-value">
                    {node.calls_per_min === null
                      ? MISSING_DASH
                      : t('map:unit.perMin', { value: formatNumber(node.calls_per_min, locale) })}
                  </span>
                  <span className="map-node__tag">{t('map:node.notInstrumented')}</span>
                </>
              )}
            </div>
          </div>
        </div>
      )}
    </div>
  );
}
