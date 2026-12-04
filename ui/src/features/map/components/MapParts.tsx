// SPDX-License-Identifier: Apache-2.0
//
// Small parts of the application map (docs/15 §9.15, §13.1): the status pill (● label, the label
// always next to the colour), the 16 px line icons of the node types (decorative, aria-hidden) and
// the legend under the map on one line (node types, line width = calls per minute, colour = error
// band, dashed = from traces).
import { useTranslation } from 'react-i18next';

import type { AppMapNode } from '../data/mapApi';
import type { ViewNode } from '../model/grouping';

export interface StatusPillProps {
  readonly status: AppMapNode['status'];
  readonly label: string;
}

/** Status pill: dot and label on the faint tone of the status (docs/15 §13.1). */
export function StatusPill({ status, label }: StatusPillProps) {
  const tone = status === null ? 'unknown' : status.toLowerCase();
  return (
    <span className={`map-pill map-pill--${tone}`} data-testid="map-status">
      <span className="map-pill__dot" aria-hidden="true" />
      {label}
    </span>
  );
}

/** The line icon of a node type (16 px, decorative). */
export function MapNodeIcon({ type }: { readonly type: ViewNode['type'] }) {
  if (type === 'group') {
    return (
      <svg className="map-icon" viewBox="0 0 16 16" width="16" height="16" aria-hidden="true">
        <rect x="2" y="2" width="9" height="9" rx="1.5" />
        <path d="M5 13.5h7.5a1.5 1.5 0 0 0 1.5-1.5V4.5" />
      </svg>
    );
  }
  if (type === 'db') {
    return (
      <svg className="map-icon" viewBox="0 0 16 16" width="16" height="16" aria-hidden="true">
        <ellipse cx="8" cy="3.5" rx="5.5" ry="2" />
        <path d="M2.5 3.5v9c0 1.1 2.5 2 5.5 2s5.5-.9 5.5-2v-9M2.5 8c0 1.1 2.5 2 5.5 2s5.5-.9 5.5-2" />
      </svg>
    );
  }
  if (type === 'external') {
    return (
      <svg className="map-icon" viewBox="0 0 16 16" width="16" height="16" aria-hidden="true">
        <circle cx="8" cy="8" r="6" />
        <path d="M2 8h12M8 2c1.8 1.7 2.6 3.7 2.6 6S9.8 12.3 8 14M8 2C6.2 3.7 5.4 5.7 5.4 8s.8 4.3 2.6 6" />
      </svg>
    );
  }
  return (
    <svg className="map-icon" viewBox="0 0 16 16" width="16" height="16" aria-hidden="true">
      <rect x="2" y="3" width="12" height="10" rx="1.5" />
      <path d="M2 6h12" />
    </svg>
  );
}

/** The legend at the foot of the map card (one line, wraps on narrow screens). */
export function MapLegend({ grouped = false }: { readonly grouped?: boolean }) {
  const { t } = useTranslation(['map', 'common']);
  return (
    <div className="map-legend" data-testid="map-legend">
      <span className="map-legend__title">{t('map:legend.title')}</span>
      <span className="map-legend__item">
        <MapNodeIcon type="app" />
        {t('map:legend.app')}
      </span>
      <span className="map-legend__item">
        <MapNodeIcon type="db" />
        {t('map:legend.db')}
      </span>
      <span className="map-legend__item">
        <MapNodeIcon type="external" />
        {t('map:legend.external')}
      </span>
      {grouped ? (
        <span className="map-legend__item" data-testid="map-legend-group">
          <MapNodeIcon type="group" />
          {t('map:legend.group')}
        </span>
      ) : null}
      <span className="map-legend__item">
        <svg
          className="map-legend__line"
          viewBox="0 0 28 10"
          width="28"
          height="10"
          aria-hidden="true"
        >
          <path d="M1 3h26" strokeWidth="1.5" />
          <path d="M1 8h26" strokeWidth="5" />
        </svg>
        {t('map:legend.width')}
      </span>
      <span className="map-legend__item">
        <svg
          className="map-legend__line map-legend__line--ok"
          viewBox="0 0 28 10"
          width="28"
          height="10"
          aria-hidden="true"
        >
          <path d="M1 5h26" strokeWidth="3" />
        </svg>
        {t('map:legend.ok')}
      </span>
      <span className="map-legend__item">
        <svg
          className="map-legend__line map-legend__line--warn"
          viewBox="0 0 28 10"
          width="28"
          height="10"
          aria-hidden="true"
        >
          <path d="M1 5h26" strokeWidth="3" />
        </svg>
        {t('map:legend.warn')}
      </span>
      <span className="map-legend__item">
        <svg
          className="map-legend__line map-legend__line--critical"
          viewBox="0 0 28 10"
          width="28"
          height="10"
          aria-hidden="true"
        >
          <path d="M1 5h26" strokeWidth="3" />
        </svg>
        {t('map:legend.critical')}
      </span>
      <span className="map-legend__item">
        <svg
          className="map-legend__line map-legend__line--trace"
          viewBox="0 0 28 10"
          width="28"
          height="10"
          aria-hidden="true"
        >
          <path d="M1 5h26" strokeWidth="2" />
        </svg>
        {t('map:legend.trace')}
      </span>
    </div>
  );
}
