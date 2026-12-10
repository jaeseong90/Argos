// SPDX-License-Identifier: Apache-2.0
//
// The side panel of the topology map (docs/25 §2, §5, ADR-0011 C-322). For a device: its state,
// type, address, vendor, namespace, open alerts, when its neighbours were read, where it is mounted
// (site / room / rack / U with links to the room and the rack), its links (each one opens the link)
// and the way to its screen. For a neighbour Argos does not monitor: what is known of it, and for
// administrators the way to register it. For a link: both ends of every member with interface
// state, speed, traffic, utilisation and errors (links to the interface screens), the protocols,
// and the traffic of the last hour of a monitored end. Every name is collected or typed text
// (SafeText only, SEC-131).
//
// Since C-327 (docs/26 §3.3): a device shows "If this device stops" (the impact section the screen
// passes in) and, for operators, the way to draw a manual link from it; a link marks its manual
// members, marks an observed member that supersedes a manual link ("observed"), and lists the
// manual links of the pair with their description, ends and state, each with "Change" for
// operators (the form also deletes).
import { useMemo, type ReactNode } from 'react';
import { useTranslation } from 'react-i18next';
import { Link } from 'react-router';

import { useManualLinks } from '../../api/topology';
import { SafeText } from '../../components/SafeText';
import { useFormat } from '../../i18n/format';
import { useClock } from '../../state/useTimeRange';
import { formatPercent } from '../../utils/format';
import { MISSING_DASH } from '../../utils/missing';
import { interfaceFilters, NdmCharts, type NdmChartSpec } from '../network/charts';
import { Ago, BitRate, InterfaceStateBadge } from '../network/parts';
import {
  ADMIN_NETWORK_PATH,
  devicePath,
  facilityRackPath,
  facilityRoomPath,
  interfacePath,
} from '../network/paths';

import { useTopologyWords } from './labels';
import {
  chartEnd,
  higher,
  MAX_DETAIL_MEMBERS,
  type LinkEndDetail,
  type TopoLinkDetail,
} from './model/detail';
import {
  linkLook,
  linksOf,
  nodeGlyph,
  nodeTone,
  otherEnd,
  pairKey,
  type LinkBundle,
  type TopoLink,
  type TopoNode,
} from './model/graph';
import { toManualLink, type ManualLinkModel } from './model/manualLinks';
import type { TopoSelection } from './TopologyCanvas';

/** The link detail as read (loading, failed or there). */
export type LinkDetailRead =
  | { readonly status: 'loading' }
  | { readonly status: 'error' }
  | { readonly status: 'ready'; readonly detail: TopoLinkDetail };

export interface TopologyPanelProps {
  readonly selection: TopoSelection;
  readonly nodes: ReadonlyMap<string, TopoNode>;
  readonly links: readonly TopoLink[];
  readonly bundles: ReadonlyMap<string, LinkBundle>;
  readonly linkDetail: LinkDetailRead | null;
  /** Administrators may register an unmanaged neighbour. */
  readonly canRegister: boolean;
  readonly onSelect: (selection: TopoSelection | null) => void;
  /** Shown under a device's facts (the impact section). */
  readonly nodeExtra?: ReactNode;
  /** Operators draw, change and delete manual links. */
  readonly canEditLinks?: boolean;
  /** Starts drawing a manual link from the device. */
  readonly onDrawLinkFrom?: (node: TopoNode) => void;
  /** Opens the form of a manual link. */
  readonly onEditManualLink?: (link: ManualLinkModel) => void;
}

const HOUR_MS = 3_600_000;
const MINUTE_MS = 60_000;

function Facts({ children }: { readonly children: ReactNode }) {
  return <dl className="topo-panel__facts">{children}</dl>;
}

function FactRow({
  label,
  children,
  testId,
}: {
  readonly label: string;
  readonly children: ReactNode;
  readonly testId?: string;
}) {
  return (
    <>
      <dt>{label}</dt>
      <dd data-testid={testId}>{children}</dd>
    </>
  );
}

function nodeBadgeClass(node: TopoNode): string {
  return `topo-panel__state topo-panel__state--${nodeTone(node.state)}`;
}

function linkBadgeClass(state: string): string {
  return `topo-panel__state topo-panel__state--link-${state}`;
}

/** The admin registration of an unmanaged neighbour, its address filled in when known. */
export function registerHref(address: string | null): string {
  return address === null || address === ''
    ? `${ADMIN_NETWORK_PATH}?tab=devices&register=1`
    : `${ADMIN_NETWORK_PATH}?tab=devices&register=${encodeURIComponent(address)}`;
}

export function TopologyPanel(props: TopologyPanelProps) {
  const { t } = useTranslation(['common', 'topology']);
  const { selection, onSelect } = props;
  let body: ReactNode;
  if (selection.kind === 'node') {
    const node = props.nodes.get(selection.id);
    body =
      node === undefined ? null : (
        <NodeDetail
          node={node}
          nodes={props.nodes}
          links={props.links}
          canRegister={props.canRegister}
          onSelect={onSelect}
          extra={props.nodeExtra}
          onDrawLink={props.canEditLinks === true ? props.onDrawLinkFrom : undefined}
        />
      );
  } else {
    const bundle = props.bundles.get(selection.key);
    body =
      bundle === undefined ? null : (
        <LinkDetail
          bundle={bundle}
          nodes={props.nodes}
          read={props.linkDetail}
          onEditManual={props.canEditLinks === true ? props.onEditManualLink : undefined}
        />
      );
  }
  return (
    <aside
      className="topo-card topo-panel"
      aria-label={t('topology:panel.label')}
      data-testid="topo-panel"
      data-kind={selection.kind}
    >
      <div className="topo-panel__close-row">
        <button
          type="button"
          className="control-button control-button--ghost"
          onClick={() => {
            onSelect(null);
          }}
          data-testid="topo-panel-close"
        >
          {t('topology:panel.close')}
        </button>
      </div>
      {body}
    </aside>
  );
}

function NodeDetail({
  node,
  nodes,
  links,
  canRegister,
  onSelect,
  extra,
  onDrawLink,
}: {
  readonly node: TopoNode;
  readonly nodes: ReadonlyMap<string, TopoNode>;
  readonly links: readonly TopoLink[];
  readonly canRegister: boolean;
  readonly onSelect: (selection: TopoSelection | null) => void;
  readonly extra?: ReactNode;
  readonly onDrawLink?: (node: TopoNode) => void;
}) {
  const { t } = useTranslation(['common', 'topology']);
  const words = useTopologyWords();
  const now = useClock(10_000);
  const own = useMemo(() => linksOf(links, node.id), [links, node.id]);
  const glyph = nodeGlyph(node.state);
  return (
    <>
      <div className="topo-panel__head">
        <h2 className="topo-panel__title" data-testid="topo-panel-title">
          <SafeText value={node.name} maxLines={2} />
        </h2>
      </div>
      <p className={nodeBadgeClass(node)} data-testid="topo-panel-state" data-state={node.state}>
        {glyph === null ? null : <span aria-hidden="true">{glyph}</span>}{' '}
        {words.nodeState(node.state)}
        {' · '}
        {words.nodeType(node)}
      </p>
      {node.kind === 'unmanaged' ? (
        <>
          <p className="topo-panel__note">{t('topology:panel.unmanaged')}</p>
          <Facts>
            <FactRow label={t('topology:panel.address')} testId="topo-panel-address">
              {node.address ?? MISSING_DASH}
            </FactRow>
          </Facts>
          {canRegister ? (
            <div className="topo-panel__actions">
              <Link
                className="control-button control-button--primary"
                to={registerHref(node.address)}
                data-testid="topo-panel-register"
              >
                {t('topology:panel.register')}
              </Link>
            </div>
          ) : null}
        </>
      ) : (
        <>
          <Facts>
            <FactRow label={t('topology:panel.address')} testId="topo-panel-address">
              {node.address ?? MISSING_DASH}
            </FactRow>
            <FactRow label={t('topology:panel.vendor')}>
              {node.vendor === null ? MISSING_DASH : <SafeText value={node.vendor} />}
            </FactRow>
            <FactRow label={t('topology:panel.namespace')}>
              {node.namespace ?? MISSING_DASH}
            </FactRow>
            <FactRow label={t('topology:panel.alerts')} testId="topo-panel-alerts">
              {node.openAlerts > 0 ? (
                <span className="topo-panel__alerts">
                  {t('topology:node.alerts', { count: node.openAlerts })}
                </span>
              ) : (
                '0'
              )}
            </FactRow>
            <FactRow label={t('topology:panel.neighbors')}>
              <Ago iso={node.neighborsAt} now={now} />
              {node.stale ? (
                <span className="topo-panel__warn"> {t('topology:link.stale')}</span>
              ) : null}
            </FactRow>
            <FactRow label={t('topology:panel.location')} testId="topo-panel-location">
              {node.location === null ? (
                <span className="ndm-muted">{t('topology:panel.notPlaced')}</span>
              ) : (
                <span className="topo-panel__location">
                  <SafeText value={node.location.site} />
                  {' / '}
                  <Link to={facilityRoomPath(node.location.roomId)}>
                    <SafeText value={node.location.room} />
                  </Link>
                  {' / '}
                  <Link to={facilityRackPath(node.location.rackId)}>
                    <SafeText value={node.location.rack} />
                  </Link>
                  {' / '}
                  {t('topology:panel.rackUnit', { u: node.location.uStart })}
                </span>
              )}
            </FactRow>
          </Facts>
          <div className="topo-panel__actions">
            <Link
              className="control-button control-button--primary"
              to={devicePath(node.id)}
              data-testid="topo-panel-open"
            >
              {t('topology:panel.openDevice')}
            </Link>
            {onDrawLink === undefined ? null : (
              <button
                type="button"
                className="control-button"
                onClick={() => {
                  onDrawLink(node);
                }}
                data-testid="topo-panel-draw-link"
              >
                {t('topology:topologyEditor.manual.drawFrom')}
              </button>
            )}
          </div>
          {extra}
        </>
      )}
      <section className="topo-panel__section" aria-labelledby="topo-panel-links">
        <h3 id="topo-panel-links">{t('topology:panel.links')}</h3>
        {own.length === 0 ? (
          <p className="ndm-muted">{t('topology:panel.noLinks')}</p>
        ) : (
          <ul className="topo-panel__list" data-testid="topo-panel-links">
            {own.map((link) => {
              const { local, remote } = otherEnd(link, node.id);
              const other = nodes.get(remote.node);
              const look = linkLook(link);
              return (
                <li key={link.id}>
                  <button
                    type="button"
                    className="topo-panel__link-row"
                    data-testid="topo-panel-link"
                    data-state={link.state}
                    onClick={() => {
                      onSelect({ kind: 'link', key: pairKey(link.a.node, link.b.node) });
                    }}
                  >
                    <span aria-hidden="true" className={linkBadgeClass(link.state)}>
                      {look.glyph ?? '—'}
                    </span>
                    <span className="topo-panel__link-name">
                      {other === undefined ? remote.node : <SafeText value={other.name} />}
                    </span>
                    <span className="topo-panel__link-if">
                      {local.interfaceName === null ? null : (
                        <SafeText value={local.interfaceName} />
                      )}
                      {link.observed === 'manual' ? (
                        <span className="topo-badge topo-badge--manual">
                          {t('topology:topologyEditor.manual.badge')}
                        </span>
                      ) : null}
                    </span>
                    <span className="visually-hidden">{words.linkState(link.state)}</span>
                  </button>
                </li>
              );
            })}
          </ul>
        )}
      </section>
    </>
  );
}

function EndCell({ end }: { readonly end: LinkEndDetail }) {
  const { t } = useTranslation(['common', 'topology']);
  return (
    <div className="topo-end" data-testid="topo-link-end" data-node={end.node}>
      <div className="topo-end__name">
        {end.node.startsWith('u:') ? (
          <SafeText value={end.nodeName} />
        ) : (
          <Link to={devicePath(end.node)}>
            <SafeText value={end.nodeName} />
          </Link>
        )}
      </div>
      <div className="topo-end__if">
        {end.interfaceName === null ? (
          MISSING_DASH
        ) : end.interfaceId !== null ? (
          <Link to={interfacePath(end.interfaceId)} data-testid="topo-link-end-if">
            <SafeText value={end.interfaceName} />
          </Link>
        ) : (
          <SafeText value={end.interfaceName} />
        )}
      </div>
      {end.monitored && end.status !== null ? (
        <InterfaceStateBadge status={end.status} />
      ) : (
        <span className="ndm-muted">{t('topology:panel.notMonitored')}</span>
      )}
    </div>
  );
}

function EndFigures({ end }: { readonly end: LinkEndDetail }) {
  const { t } = useTranslation(['common', 'topology']);
  const format = useFormat();
  const percent = (value: number | null): string =>
    value === null ? MISSING_DASH : formatPercent(value / 100, format.locale, 1);
  if (!end.monitored) {
    return null;
  }
  return (
    <Facts>
      <FactRow label={t('topology:panel.speed')}>
        <BitRate value={end.speedBps} />
      </FactRow>
      <FactRow label={t('topology:panel.in')}>
        <BitRate value={end.inBps} />
      </FactRow>
      <FactRow label={t('topology:panel.out')}>
        <BitRate value={end.outBps} />
      </FactRow>
      <FactRow label={t('topology:panel.utilization')}>
        {percent(higher(end.inUtilization, end.outUtilization))}
      </FactRow>
      <FactRow label={t('topology:panel.errors')}>
        {percent(higher(end.inErrors, end.outErrors))}
      </FactRow>
    </Facts>
  );
}

function LinkDetail({
  bundle,
  nodes,
  read,
  onEditManual,
}: {
  readonly bundle: LinkBundle;
  readonly nodes: ReadonlyMap<string, TopoNode>;
  readonly read: LinkDetailRead | null;
  readonly onEditManual?: (link: ManualLinkModel) => void;
}) {
  const { t } = useTranslation(['common', 'topology']);
  const words = useTopologyWords();
  const a = nodes.get(bundle.a);
  const b = nodes.get(bundle.b);
  const look = linkLook(bundle);
  return (
    <>
      <div className="topo-panel__head">
        <h2 className="topo-panel__title" data-testid="topo-panel-title">
          {a === undefined ? bundle.a : <SafeText value={a.name} />}
          {' ↔ '}
          {b === undefined ? bundle.b : <SafeText value={b.name} />}
        </h2>
      </div>
      <p
        className={linkBadgeClass(bundle.state)}
        data-testid="topo-panel-state"
        data-state={bundle.state}
      >
        {look.glyph === null ? null : <span aria-hidden="true">{look.glyph} </span>}
        {words.linkState(bundle.state)}
        {bundle.count > 1 ? ` · ${t('topology:link.members', { count: bundle.count })}` : ''}
        {bundle.countDown > 0 && bundle.count > 1
          ? ` · ${t('topology:link.membersDown', { down: bundle.countDown, count: bundle.count })}`
          : ''}
      </p>
      {bundle.manual ? (
        <p className="topo-panel__note" data-testid="topo-panel-manual">
          {t('topology:topologyEditor.manual.bundleNote')}
        </p>
      ) : bundle.oneSide ? (
        <p className="topo-panel__note">{t('topology:link.oneSide')}</p>
      ) : null}
      {bundle.stale ? <p className="topo-panel__warn">{t('topology:link.stale')}</p> : null}
      {read === null || read.status === 'loading' ? (
        <p className="ndm-muted" role="status">
          {t('topology:panel.loading')}
        </p>
      ) : read.status === 'error' ? (
        <p className="topo-panel__warn" role="alert" data-testid="topo-panel-error">
          {t('topology:panel.failed')}
        </p>
      ) : (
        <LinkMembers detail={read.detail} preferNode={bundle.a} />
      )}
      {bundle.manual || bundle.manualLinks > 0 ? (
        <ManualLinksOfPair bundle={bundle} onEdit={onEditManual} />
      ) : null}
    </>
  );
}

/** The manual links of a pair of devices (read from one end's list, kept to this pair). */
function ManualLinksOfPair({
  bundle,
  onEdit,
}: {
  readonly bundle: LinkBundle;
  readonly onEdit?: (link: ManualLinkModel) => void;
}) {
  const { t } = useTranslation(['common', 'topology']);
  const words = useTopologyWords();
  const query = useManualLinks(bundle.a);
  const links = useMemo(
    () =>
      (query.data?.data.links ?? []).map(toManualLink).filter((link) => link.key === bundle.key),
    [query.data, bundle.key],
  );
  return (
    <section className="topo-panel__section" aria-labelledby="topo-panel-manual-links">
      <h3 id="topo-panel-manual-links">{t('topology:topologyEditor.manual.title')}</h3>
      {query.data === undefined ? (
        query.isError ? (
          <p className="topo-panel__warn" role="alert" data-testid="topo-manual-links-error">
            {t('topology:topologyEditor.manual.listFailed')}
          </p>
        ) : (
          <p className="ndm-muted" role="status">
            {t('topology:panel.loading')}
          </p>
        )
      ) : links.length === 0 ? (
        <p className="ndm-muted">{t('topology:topologyEditor.manual.none')}</p>
      ) : (
        <ul className="topo-panel__list" data-testid="topo-manual-links">
          {links.map((link) => (
            <li
              key={link.id}
              className="topo-manual"
              data-testid="topo-manual-link"
              data-id={link.id}
              data-state={link.state}
              data-observed={link.observed ? 'true' : 'false'}
            >
              <p className="topo-manual__badges">
                <span className="topo-badge topo-badge--manual">
                  {t('topology:topologyEditor.manual.badge')}
                </span>
                {link.observed ? (
                  <span className="topo-badge" data-testid="topo-manual-observed">
                    {t('topology:topologyEditor.manual.observed')}
                  </span>
                ) : null}
                <span className={linkBadgeClass(link.state)}>{words.linkState(link.state)}</span>
              </p>
              <p className="topo-manual__ends">
                <ManualEnd end={link.a} />
                {' ↔ '}
                <ManualEnd end={link.b} />
              </p>
              {link.description === null ? null : (
                <p className="topo-manual__description" data-testid="topo-manual-link-description">
                  <SafeText value={link.description} maxLines={3} />
                </p>
              )}
              {link.observed ? (
                <p className="ndm-muted">{t('topology:topologyEditor.manual.observedNote')}</p>
              ) : null}
              {onEdit === undefined ? null : (
                <button
                  type="button"
                  className="control-button"
                  onClick={() => {
                    onEdit(link);
                  }}
                  data-testid="topo-manual-edit"
                >
                  {t('topology:topologyEditor.manual.change')}
                </button>
              )}
            </li>
          ))}
        </ul>
      )}
    </section>
  );
}

function ManualEnd({ end }: { readonly end: ManualLinkModel['a'] }) {
  const { t } = useTranslation(['common', 'topology']);
  return (
    <span className="topo-manual__end-name">
      <Link to={devicePath(end.device)}>
        <SafeText value={end.deviceName} />
      </Link>
      {' · '}
      {end.interfaceName === null ? (
        <span className="ndm-muted">{t('topology:topologyEditor.manual.anyInterface')}</span>
      ) : end.interfaceId !== null ? (
        <Link to={interfacePath(end.interfaceId)}>
          <SafeText value={end.interfaceName} />
        </Link>
      ) : (
        <SafeText value={end.interfaceName} />
      )}
    </span>
  );
}

function LinkMembers({
  detail,
  preferNode,
}: {
  readonly detail: TopoLinkDetail;
  readonly preferNode: string;
}) {
  const { t } = useTranslation(['common', 'topology']);
  const words = useTopologyWords();
  const now = useClock(MINUTE_MS);
  const end = chartEnd(detail, preferNode);
  const to = Math.floor(now / MINUTE_MS) * MINUTE_MS;
  const range = useMemo(() => ({ from: to - HOUR_MS, to }), [to]);
  const deviceName = end === null ? '' : String(end.nodeName);
  const ifaceName = end?.interfaceName === null || end === null ? '' : String(end.interfaceName);
  const filters = useMemo(
    () => interfaceFilters({ name: deviceName }, { name: ifaceName }),
    [deviceName, ifaceName],
  );
  const specs = useMemo(
    (): NdmChartSpec[] => [
      {
        id: 'bps',
        title: t('topology:panel.traffic'),
        metric: 'snmp_if_bits_per_second',
        unit: 'bitsPerSecond',
        groupBy: 'direction',
        time: 'avg',
        space: 'sum',
      },
    ],
    [t],
  );
  return (
    <>
      <section className="topo-panel__section" aria-labelledby="topo-panel-members">
        <h3 id="topo-panel-members">{t('topology:panel.members')}</h3>
        <ol className="topo-panel__list" data-testid="topo-panel-members">
          {detail.members.map((member) => (
            <li
              key={member.id}
              className="topo-member"
              data-testid="topo-link-member"
              data-state={member.state}
            >
              <p className={linkBadgeClass(member.state)}>
                {words.linkState(member.state)}
                {member.protocols.length > 0
                  ? ` · ${member.protocols
                      .map((p) =>
                        p === 'manual'
                          ? t('topology:topologyEditor.manual.badge')
                          : p.toUpperCase(),
                      )
                      .join(', ')}`
                  : ''}
                {member.oneSide ? ` · ${t('topology:link.oneSide')}` : ''}
              </p>
              {member.manual === true ? (
                <p className="topo-member__manual" data-testid="topo-link-member-manual">
                  <span className="topo-badge topo-badge--manual">
                    {t('topology:topologyEditor.manual.badge')}
                  </span>{' '}
                  {t('topology:topologyEditor.manual.memberNote')}
                </p>
              ) : member.manualLinkId !== undefined && member.manualLinkId !== null ? (
                <p className="topo-member__manual" data-testid="topo-link-member-observed">
                  <span className="topo-badge">{t('topology:topologyEditor.manual.observed')}</span>{' '}
                  {t('topology:topologyEditor.manual.supersededNote')}
                </p>
              ) : null}
              <div className="topo-member__ends">
                <div>
                  <EndCell end={member.a} />
                  <EndFigures end={member.a} />
                </div>
                <div>
                  <EndCell end={member.b} />
                  <EndFigures end={member.b} />
                </div>
              </div>
            </li>
          ))}
        </ol>
        {detail.members.length >= MAX_DETAIL_MEMBERS ? (
          <p className="ndm-muted">{t('topology:panel.memberLimit')}</p>
        ) : null}
      </section>
      <section className="topo-panel__section" aria-labelledby="topo-panel-traffic">
        <h3 id="topo-panel-traffic">{t('topology:panel.traffic')}</h3>
        {end === null ? (
          <p className="ndm-muted" data-testid="topo-panel-no-traffic">
            {t('topology:panel.noTraffic')}
          </p>
        ) : (
          <NdmCharts
            specs={specs}
            filters={filters}
            range={range}
            refetchMs={MINUTE_MS}
            data-testid="topo-panel-chart"
          />
        )}
      </section>
    </>
  );
}
