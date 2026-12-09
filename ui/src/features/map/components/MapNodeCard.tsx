// SPDX-License-Identifier: Apache-2.0
//
// One node of the application map (docs/15 §9.15, §13.1): an application card (status pill with
// dot and label, name and environment, TPS, p95, error rate; DOWN, WARN and STALE cards take the
// faint tone of their status on border and background, no side band), a database (cylinder, host
// and database without the JDBC scheme, SQL time), an external host (globe, host without the
// scheme, calls per minute, "Not instrumented") or a group of one application's databases and
// hosts ("3 databases · 4 hosts", calls per minute; Enter or a click shows them, ADR-0010 C-271).
// Long database and host names lose their middle on the card and stay whole in the tooltip.
// Collected names render through SafeText only (SEC-60). A button for the keyboard (Tab, Enter,
// Space) and a drag handle for the pointer; the canvas handles both. Below the far zoom the canvas
// hides the numbers and the cards show their names large (map.css, `map-canvas__world--far`).
import type { KeyboardEvent, PointerEvent } from 'react';
import { useTranslation } from 'react-i18next';

import { Hint } from '../../../components/Hint';
import { SafeText } from '../../../components/SafeText';
import { formatDuration, formatPercent, formatRate } from '../../../utils/format';
import { MISSING_DASH } from '../../../utils/missing';
import type { AppMapNode } from '../data/mapApi';
import type { GroupNode, ViewNode } from '../model/grouping';
import type { Box } from '../model/mapModel';
import { errorBand, perSecond } from '../model/mapModel';
import { nodeShortName } from '../model/nodeLabel';

import { MapNodeIcon, StatusPill } from './MapParts';

export interface MapNodeCardProps {
  readonly node: ViewNode;
  /** The application a group belongs to (its name names the group for assistive technology). */
  readonly owner?: ViewNode | null;
  readonly box: Box;
  /** Id of the element that names the node (edges refer to it). */
  readonly labelId: string;
  readonly center: boolean;
  readonly selected: boolean;
  readonly dimmed: boolean;
  /** The pointer is over the node (its edges are highlighted). */
  readonly hovered?: boolean;
  readonly onHover?: (hovered: boolean) => void;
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
    case 'BUSY':
      return ' map-node--busy';
    default:
      return '';
  }
}

/** A database or host name: short on the card, the whole name in the tooltip. */
function ShortName({ node }: { readonly node: AppMapNode & { readonly type: 'db' | 'external' } }) {
  const short = nodeShortName(node.type, node.name);
  if (short === node.name) {
    return <SafeText value={node.name} mono />;
  }
  return (
    <Hint title={<SafeText value={node.name} maxLines={0} peek={false} mono />}>
      <span className="map-node__short">
        <SafeText value={short} mono peek={false} />
      </span>
    </Hint>
  );
}

function GroupBody({
  node,
  owner,
  labelId,
  locale,
}: {
  readonly node: GroupNode;
  readonly owner: ViewNode | null;
  readonly labelId: string;
  readonly locale: string;
}) {
  const { t } = useTranslation(['map', 'common']);
  const parts: string[] = [];
  if (node.dbCount > 0) {
    parts.push(t('map:group.databases', { count: node.dbCount }));
  }
  if (node.externalCount > 0) {
    parts.push(t('map:group.hosts', { count: node.externalCount }));
  }
  const band = errorBand(node.error_rate);
  const before = t('map:group.aria.before');
  return (
    <div className="map-node__row">
      <MapNodeIcon type="group" />
      <div className="map-node__body">
        <div className="map-node__name map-node__name--group" id={labelId}>
          <span className="visually-hidden">
            {before === '' ? null : `${before} `}
            {owner !== null && owner.type === 'app' ? <SafeText value={owner.name} /> : null}
            {`${t('map:group.aria.after')} `}
          </span>
          {parts.map((part, index) => (
            <span key={part}>
              {index > 0 ? ' · ' : null}
              <span className="map-node__group-part">{part}</span>
            </span>
          ))}
        </div>
        <div className="map-node__sub">
          <span className="map-node__sub-value">
            {node.calls_per_min === null
              ? MISSING_DASH
              : formatRate(perSecond(node.calls_per_min) ?? 0, locale)}
          </span>
          {band === 'ok' || node.error_rate === null ? null : (
            <span className={`map-node__errors map-node__errors--${band}`}>
              {t('map:metric.errorRate')} {formatPercent(node.error_rate, locale)}
            </span>
          )}
          <span className="map-node__expand" aria-hidden="true">
            {t('map:group.show')}
          </span>
        </div>
      </div>
    </div>
  );
}

export function MapNodeCard({
  node,
  owner = null,
  box,
  labelId,
  center,
  selected,
  dimmed,
  hovered = false,
  onHover,
  onPointerDown,
  onPointerMove,
  onPointerUp,
  onKeyDown,
}: MapNodeCardProps) {
  const { t, i18n } = useTranslation(['map', 'common']);
  const locale = i18n.resolvedLanguage ?? 'en';
  const status = node.type === 'app' ? node.status : null;
  const classes =
    `map-node map-node--${node.type}` +
    (node.type === 'app' ? statusClass(status) : '') +
    (center ? ' map-node--center' : '') +
    (selected ? ' map-node--selected' : '') +
    (hovered ? ' map-node--hover' : '') +
    (dimmed ? ' map-node--dimmed' : '');
  const statusLabel =
    status === null
      ? t('common:component.status.unknown')
      : t(`common:component.status.${status.toLowerCase() as 'up' | 'warn' | 'stale' | 'down'}`);
  const ariaType =
    node.type === 'app'
      ? t('map:node.aria.app', { status: statusLabel })
      : node.type === 'db'
        ? t('map:node.aria.db')
        : node.type === 'external'
          ? t('map:node.aria.external')
          : node.type === 'restricted'
            ? t('map:node.aria.restricted')
            : t('map:group.aria.type');

  let body;
  if (node.type === 'group') {
    body = <GroupBody node={node} owner={owner} labelId={labelId} locale={locale} />;
  } else if (node.type === 'app') {
    body = (
      <>
        <div className="map-node__head">
          <StatusPill status={node.status} label={statusLabel} />
          {center ? <span className="map-node__center">{t('map:node.centre')}</span> : null}
        </div>
        <div className="map-node__title">
          <span className="map-node__name" id={labelId}>
            <SafeText value={node.name} />
          </span>
          <span className="map-node__env">
            <SafeText value={node.env} />
          </span>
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
    );
  } else if (node.type === 'restricted') {
    // Every application the user may not see (ADR-0010 C-276): one node, no name, no figures.
    body = (
      <div className="map-node__row">
        <MapNodeIcon type={node.type} />
        <div className="map-node__body">
          <div className="map-node__name" id={labelId} data-testid="map-node-restricted">
            {t('map:node.restricted')}
          </div>
        </div>
      </div>
    );
  } else {
    const dependency = node as AppMapNode & { readonly type: 'db' | 'external' };
    body = (
      <div className="map-node__row">
        <MapNodeIcon type={node.type} />
        <div className="map-node__body">
          <div className="map-node__name map-node__name--mono" id={labelId}>
            <ShortName node={dependency} />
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
                    : formatRate(perSecond(node.calls_per_min) ?? 0, locale)}
                </span>
                <span className="map-node__tag">{t('map:node.notInstrumented')}</span>
              </>
            )}
          </div>
        </div>
      </div>
    );
  }

  return (
    <div
      className={classes}
      // React sets style through the CSSOM, which CSP style-src allows (docs/16 §9.9).
      style={{ left: box.x, top: box.y, width: box.width, height: box.height }}
      role="button"
      tabIndex={0}
      aria-pressed={node.type === 'group' ? undefined : selected}
      aria-expanded={node.type === 'group' ? false : undefined}
      aria-labelledby={labelId}
      aria-describedby={`${labelId}-type`}
      data-testid="map-node"
      data-node={node.id}
      data-type={node.type}
      data-status={status ?? undefined}
      data-center={center || undefined}
      onPointerDown={onPointerDown}
      onPointerMove={onPointerMove}
      onPointerUp={onPointerUp}
      onPointerEnter={() => {
        onHover?.(true);
      }}
      onPointerLeave={() => {
        onHover?.(false);
      }}
      onKeyDown={onKeyDown}
    >
      <span id={`${labelId}-type`} className="visually-hidden">
        {ariaType}
      </span>
      {body}
    </div>
  );
}
