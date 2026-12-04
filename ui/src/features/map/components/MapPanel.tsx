// SPDX-License-Identifier: Apache-2.0
//
// The details beside the map (docs/15 §9.15 "노드 클릭 → 오른쪽 패널, 간선 클릭 → 그 호출의 통계"):
// a node's key numbers, who calls it and whom it calls, and links to the dashboard, services, SQL
// and external call screens with the range, kind and environment carried (docs/15 §5); an edge's
// numbers with where they come from (the caller's complete statistics, or traces of the window)
// and the screen that breaks it down. Collected names through SafeText only (SEC-60).
import type { ReactNode } from 'react';
import { useTranslation } from 'react-i18next';
import { Link } from 'react-router';

import { SafeText } from '../../../components/SafeText';
import type { CommonState } from '../../../state/urlState';
import { formatDuration, formatNumber, formatPercent, formatRate } from '../../../utils/format';
import { MISSING_DASH } from '../../../utils/missing';
import type { AppMapEdge, AppMapNode } from '../data/mapApi';
import { appIdOf, appLinks, externalHostHref, perSecond } from '../model/mapModel';

import { edgeKey, type MapSelection } from './MapCanvas';
import { MapNodeIcon, StatusPill } from './MapParts';

export interface MapPanelProps {
  readonly selection: MapSelection;
  readonly nodes: readonly AppMapNode[];
  readonly edges: readonly AppMapEdge[];
  readonly centerId: string | null;
  /** The carried keys of the current URL. */
  readonly carried: Partial<CommonState>;
  readonly onSelect: (selection: MapSelection | null) => void;
}

interface Figure {
  readonly label: string;
  readonly value: string;
  readonly bad?: boolean;
  readonly testId: string;
}

function Figures({ figures }: { readonly figures: readonly Figure[] }) {
  return (
    <dl className="map-panel__figures">
      {figures.map((f) => (
        <div key={f.testId} className="map-panel__figure" data-testid={f.testId}>
          <dt>{f.label}</dt>
          <dd className={f.bad === true ? 'map-panel__value--bad' : undefined}>{f.value}</dd>
        </div>
      ))}
    </dl>
  );
}

function Section({ title, children }: { readonly title: string; readonly children: ReactNode }) {
  return (
    <section className="map-panel__section">
      <h3 className="map-panel__section-title">{title}</h3>
      {children}
    </section>
  );
}

export function MapPanel({ selection, nodes, edges, centerId, carried, onSelect }: MapPanelProps) {
  const { t, i18n } = useTranslation(['map', 'common']);
  const locale = i18n.resolvedLanguage ?? 'en';
  const byId = new Map(nodes.map((n) => [n.id, n]));
  const ms = (v: number | null): string => (v === null ? MISSING_DASH : formatDuration(v, locale));
  const pct = (v: number | null): string => (v === null ? MISSING_DASH : formatPercent(v, locale));
  // Rates per second, like the applications' TPS (the answer counts per minute).
  const perMin = (v: number | null): string => {
    const rate = perSecond(v);
    return rate === null ? MISSING_DASH : formatRate(rate, locale);
  };
  const statusLabel = (status: AppMapNode['status']): string =>
    status === null
      ? t('common:component.status.unknown')
      : t(`common:component.status.${status.toLowerCase() as 'up' | 'warn' | 'stale' | 'down'}`);

  const neighbourList = (list: readonly AppMapEdge[], side: 'from' | 'to', testId: string) =>
    list.length === 0 ? (
      <p className="map-panel__none">{t('map:panel.none')}</p>
    ) : (
      <ul className="map-panel__list" data-testid={testId}>
        {list.map((e) => {
          const other = byId.get(e[side]);
          return (
            <li key={edgeKey(e)}>
              <button
                type="button"
                className="map-panel__neighbour"
                onClick={() => {
                  onSelect({ kind: 'edge', key: edgeKey(e) });
                }}
              >
                {other === undefined ? null : <MapNodeIcon type={other.type} />}
                <SafeText value={other?.name} />
                <span className="map-panel__neighbour-rate">{perMin(e.calls_per_min)}</span>
              </button>
            </li>
          );
        })}
      </ul>
    );

  let title: ReactNode;
  let body: ReactNode;
  if (selection.kind === 'node') {
    const node = byId.get(selection.id);
    if (node === undefined) {
      return null;
    }
    const incoming = edges.filter((e) => e.to === node.id);
    const outgoing = edges.filter((e) => e.from === node.id);
    const callers = neighbourList(incoming, 'from', 'map-panel-callers');
    const callees = neighbourList(outgoing, 'to', 'map-panel-callees');
    title = (
      <>
        <span className="map-panel__type">
          <MapNodeIcon type={node.type} />
          {t(`map:type.${node.type}`)}
        </span>
        <span className="map-panel__name" data-testid="map-panel-name">
          <SafeText value={node.name} maxLines={2} mono={node.type !== 'app'} />
        </span>
      </>
    );
    if (node.type === 'app' && node.app_id !== null) {
      const links = appLinks(node.app_id, carried);
      body = (
        <>
          <div className="map-panel__meta">
            <StatusPill status={node.status} label={statusLabel(node.status)} />
            <SafeText value={node.env} />
          </div>
          <Figures
            figures={[
              {
                label: t('map:metric.transactions'),
                value: formatNumber(node.calls, locale),
                testId: 'map-panel-calls',
              },
              {
                label: t('map:metric.tps'),
                value: node.tps === null ? MISSING_DASH : formatRate(node.tps, locale),
                testId: 'map-panel-tps',
              },
              { label: t('map:metric.p95'), value: ms(node.p95_ms), testId: 'map-panel-p95' },
              {
                label: t('map:metric.errorRate'),
                value: pct(node.error_rate),
                bad: node.error_rate !== null && node.error_rate >= 0.05,
                testId: 'map-panel-errors',
              },
            ]}
          />
          {node.hosts.length > 0 ? (
            <Section title={t('map:panel.reachedAs')}>
              <ul className="map-panel__hosts">
                {node.hosts.map((h) => (
                  <li key={h}>
                    <SafeText value={h} mono />
                  </li>
                ))}
              </ul>
            </Section>
          ) : null}
          <Section title={t('map:panel.callers')}>{callers}</Section>
          <Section title={t('map:panel.callees')}>{callees}</Section>
          <Section title={t('map:panel.open')}>
            <nav className="map-panel__links" data-testid="map-panel-links">
              <Link to={links.dashboard} data-testid="map-link-dashboard">
                {t('map:panel.dashboard')}
              </Link>
              <Link to={links.services} data-testid="map-link-services">
                {t('map:panel.services')}
              </Link>
              <Link to={links.sql} data-testid="map-link-sql">
                {t('map:panel.sql')}
              </Link>
              <Link to={links.external} data-testid="map-link-external">
                {t('map:panel.external')}
              </Link>
              {node.id === centerId ? null : (
                <Link to={links.map} data-testid="map-link-centre">
                  {t('map:panel.centre')}
                </Link>
              )}
            </nav>
          </Section>
        </>
      );
    } else {
      const figures: Figure[] = [
        {
          label: node.type === 'db' ? t('map:metric.executions') : t('map:metric.calls'),
          value: formatNumber(node.calls, locale),
          testId: 'map-panel-calls',
        },
        {
          label: t('map:metric.callsPerMin'),
          value: perMin(node.calls_per_min),
          testId: 'map-panel-rate',
        },
      ];
      if (node.type === 'db') {
        figures.push({
          label: t('map:metric.sqlTime'),
          value: ms(node.sql_time_ms),
          testId: 'map-panel-sql-time',
        });
      }
      figures.push(
        { label: t('map:metric.p95'), value: ms(node.p95_ms), testId: 'map-panel-p95' },
        {
          label: t('map:metric.errorRate'),
          value: pct(node.error_rate),
          bad: node.error_rate !== null && node.error_rate >= 0.05,
          testId: 'map-panel-errors',
        },
      );
      if (node.type === 'external') {
        figures.push({
          label: t('map:metric.timeoutRate'),
          value: pct(node.timeout_rate),
          testId: 'map-panel-timeouts',
        });
      }
      body = (
        <>
          {node.type === 'external' ? (
            <p className="map-panel__note">{t('map:panel.notInstrumented')}</p>
          ) : null}
          <Figures figures={figures} />
          {node.estimated ? <p className="map-panel__hint">{t('map:metric.estimated')}</p> : null}
          <Section title={t('map:panel.callers')}>
            {incoming.length === 0 ? (
              <p className="map-panel__none">{t('map:panel.none')}</p>
            ) : (
              <ul className="map-panel__list" data-testid="map-panel-callers">
                {incoming.map((e) => {
                  const caller = byId.get(e.from);
                  const callerApp = appIdOf(e.from);
                  const href =
                    callerApp === null
                      ? null
                      : node.type === 'db'
                        ? appLinks(callerApp, carried).sql
                        : node.host_id === null
                          ? appLinks(callerApp, carried).external
                          : externalHostHref(callerApp, node.host_id, carried);
                  return (
                    <li key={edgeKey(e)} className="map-panel__caller">
                      <SafeText value={caller?.name} />
                      <span className="map-panel__neighbour-rate">{perMin(e.calls_per_min)}</span>
                      {href === null ? null : (
                        <Link to={href} data-testid="map-link-caller">
                          {node.type === 'db' ? t('map:panel.sql') : t('map:panel.external')}
                        </Link>
                      )}
                    </li>
                  );
                })}
              </ul>
            )}
          </Section>
        </>
      );
    }
  } else {
    const edge = edges.find((e) => edgeKey(e) === selection.key);
    if (edge === undefined) {
      return null;
    }
    const from = byId.get(edge.from);
    const to = byId.get(edge.to);
    const callerApp = appIdOf(edge.from);
    const calleeApp = appIdOf(edge.to);
    let link: { href: string; label: string } | null = null;
    if (edge.basis === 'trace' && calleeApp !== null) {
      link = { href: appLinks(calleeApp, carried).services, label: t('map:panel.calleeServices') };
    } else if (callerApp !== null && to?.type === 'db') {
      link = { href: appLinks(callerApp, carried).sql, label: t('map:panel.callerSql') };
    } else if (callerApp !== null && to?.type === 'external' && to.host_id !== null) {
      link = {
        href: externalHostHref(callerApp, to.host_id, carried),
        label: t('map:panel.hostDetail'),
      };
    } else if (callerApp !== null) {
      link = { href: appLinks(callerApp, carried).external, label: t('map:panel.callerExternal') };
    }
    title = (
      <>
        <span className="map-panel__type">{t('map:panel.edgeTitle')}</span>
        <span className="map-panel__name" data-testid="map-panel-name">
          <SafeText value={from?.name} />
          <span className="map-panel__arrow" aria-hidden="true">
            →
          </span>
          <SafeText value={to?.name} />
        </span>
      </>
    );
    const figures: Figure[] = [
      {
        label: t('map:metric.calls'),
        value: formatNumber(edge.calls, locale),
        testId: 'map-panel-calls',
      },
      {
        label: t('map:metric.callsPerMin'),
        value: perMin(edge.calls_per_min),
        testId: 'map-panel-rate',
      },
      { label: t('map:metric.avg'), value: ms(edge.avg_ms), testId: 'map-panel-avg' },
      { label: t('map:metric.p95'), value: ms(edge.p95_ms), testId: 'map-panel-p95' },
      {
        label: t('map:metric.errorRate'),
        value: pct(edge.error_rate),
        bad: edge.error_rate !== null && edge.error_rate >= 0.05,
        testId: 'map-panel-errors',
      },
    ];
    if (edge.timeout_rate !== null) {
      figures.push({
        label: t('map:metric.timeoutRate'),
        value: pct(edge.timeout_rate),
        testId: 'map-panel-timeouts',
      });
    }
    if (edge.time_share !== null) {
      figures.push({
        label: t('map:metric.timeShare'),
        value: pct(edge.time_share),
        testId: 'map-panel-share',
      });
    }
    body = (
      <>
        <dl className="map-panel__ends">
          <div>
            <dt>{t('map:panel.from')}</dt>
            <dd>
              <SafeText value={from?.name} />
            </dd>
          </div>
          <div>
            <dt>{t('map:panel.to')}</dt>
            <dd>
              <SafeText value={to?.name} />
            </dd>
          </div>
        </dl>
        <Figures figures={figures} />
        <p className="map-panel__hint" data-testid="map-panel-basis">
          {edge.basis === 'trace' ? t('map:panel.basis.trace') : t('map:panel.basis.client')}
          {edge.estimated ? ` ${t('map:metric.estimated')}` : ''}
        </p>
        {link === null ? null : (
          <Section title={t('map:panel.open')}>
            <nav className="map-panel__links" data-testid="map-panel-links">
              <Link to={link.href} data-testid="map-link-edge">
                {link.label}
              </Link>
            </nav>
          </Section>
        )}
      </>
    );
  }

  return (
    <aside
      className="map-card map-panel"
      aria-label={t('map:panel.region')}
      data-testid="map-panel"
      data-selection={selection.kind === 'node' ? selection.id : selection.key}
    >
      <header className="map-panel__header">
        <h2 className="map-panel__title">{title}</h2>
        <button
          type="button"
          className="map-panel__close"
          aria-label={t('map:panel.close')}
          title={t('map:panel.close')}
          data-testid="map-panel-close"
          onClick={() => {
            onSelect(null);
          }}
        >
          <svg viewBox="0 0 16 16" width="16" height="16" aria-hidden="true">
            <path d="M4 4l8 8M12 4l-8 8" />
          </svg>
        </button>
      </header>
      {body}
    </aside>
  );
}
