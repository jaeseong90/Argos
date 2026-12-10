// SPDX-License-Identifier: Apache-2.0
//
// "If this device stops" in the side panel of a device (docs/26 §3.3, ADR-0011 C-327): the root
// the impact was computed from and why (the top of the administrator dependencies, else the core
// device with the most links), how many devices and unmanaged neighbours would lose their
// connection, how many of them the viewer may not see (counted only, SEC-135), and the affected
// list worst first with the way to each device's screen. The map highlights the same answer. The
// section opens by itself for a device that is down or not responding, and on request for any
// other device. Every name is collected or typed (SafeText only, SEC-131).
import { useState } from 'react';
import { useTranslation } from 'react-i18next';
import { Link } from 'react-router';

import { SafeText } from '../../components/SafeText';
import { devicePath } from '../network/paths';

import { useTopologyWords } from './labels';
import { nodeGlyph, nodeTone, type TopoNode } from './model/graph';
import { affectedInOrder } from './model/impact';
import type { ImpactRead } from './useTopologyImpact';

/** Rows listed before "show all". */
export const IMPACT_LIST_ROWS = 50;

/** The mark of a row without a state glyph (an unmanaged neighbour). */
const NO_STATE_GLYPH = '○';

export interface TopologyImpactSectionProps {
  readonly node: TopoNode;
  /** The impact as read (null while it is not shown). */
  readonly read: ImpactRead | null;
  readonly shown: boolean;
  readonly onShow: (shown: boolean) => void;
}

export function TopologyImpactSection({ node, read, shown, onShow }: TopologyImpactSectionProps) {
  const { t } = useTranslation(['common', 'topology']);
  const words = useTopologyWords();
  const [all, setAll] = useState(false);
  return (
    <section
      className="topo-panel__section topo-impact"
      aria-labelledby="topo-impact-title"
      data-testid="topo-impact"
      data-shown={shown ? 'true' : 'false'}
    >
      <div className="topo-impact__head">
        <h3 id="topo-impact-title">{t('topology:topologyEditor.impact.title')}</h3>
        <button
          type="button"
          className={`control-button${shown ? '' : ' control-button--primary'}`}
          aria-pressed={shown}
          onClick={() => {
            onShow(!shown);
          }}
          data-testid="topo-impact-toggle"
        >
          {shown
            ? t('topology:topologyEditor.impact.hide')
            : t('topology:topologyEditor.impact.show')}
        </button>
      </div>
      {!shown ? (
        <p className="ndm-muted">{t('topology:topologyEditor.impact.offer')}</p>
      ) : read === null || read.status === 'loading' ? (
        <p className="ndm-muted" role="status" data-testid="topo-impact-loading">
          {t('topology:topologyEditor.impact.loading')}
        </p>
      ) : read.status === 'error' ? (
        <p className="topo-panel__warn" role="alert" data-testid="topo-impact-error">
          {read.notFound
            ? t('topology:topologyEditor.impact.notFound')
            : t('topology:topologyEditor.impact.failed')}
        </p>
      ) : (
        <ImpactBody read={read} all={all} onAll={setAll} nodeName={node} words={words} />
      )}
    </section>
  );
}

function ImpactBody({
  read,
  all,
  onAll,
  nodeName,
  words,
}: {
  readonly read: Extract<ImpactRead, { status: 'ready' }>;
  readonly all: boolean;
  readonly onAll: (all: boolean) => void;
  readonly nodeName: TopoNode;
  readonly words: ReturnType<typeof useTopologyWords>;
}) {
  const { t } = useTranslation(['common', 'topology']);
  const impact = read.impact;
  const rows = affectedInOrder(impact);
  const listed = all ? rows : rows.slice(0, IMPACT_LIST_ROWS);
  const total = impact.affectedDevices + impact.affectedUnmanaged;
  return (
    <>
      {read.stale ? (
        <p className="topo-panel__warn" role="status" data-testid="topo-impact-stale">
          {t('topology:topologyEditor.impact.stale')}
        </p>
      ) : null}
      <p className="topo-impact__summary" data-testid="topo-impact-summary" data-count={total}>
        {total === 0
          ? t('topology:topologyEditor.impact.none')
          : t('topology:topologyEditor.impact.summary', {
              devices: t('topology:topologyEditor.impact.devices', {
                count: impact.affectedDevices,
              }),
              neighbours: t('topology:topologyEditor.impact.neighbours', {
                count: impact.affectedUnmanaged,
              }),
            })}
      </p>
      <p className="topo-impact__root" data-testid="topo-impact-root" data-basis={impact.rootBasis}>
        {impact.rootBasis === 'none' || impact.root === null ? (
          t('topology:topologyEditor.impact.basis.none')
        ) : impact.rootBasis === 'self' || impact.root.id === nodeName.id ? (
          t('topology:topologyEditor.impact.basis.self')
        ) : (
          <>
            {t(`topology:topologyEditor.impact.basis.${impact.rootBasis}`)}{' '}
            <Link to={devicePath(impact.root.id)} data-testid="topo-impact-root-link">
              <SafeText value={impact.root.name} />
            </Link>
          </>
        )}
      </p>
      {impact.hiddenAffected > 0 ? (
        <p className="ndm-muted" data-testid="topo-impact-hidden">
          {t('topology:topologyEditor.impact.hidden', { count: impact.hiddenAffected })}
        </p>
      ) : null}
      {impact.truncated ? (
        <p className="topo-panel__warn" data-testid="topo-impact-truncated">
          {t('topology:topologyEditor.impact.truncated')}
        </p>
      ) : null}
      {listed.length === 0 ? null : (
        <ul className="topo-panel__list topo-impact__list" data-testid="topo-impact-list">
          {listed.map((row) => {
            const glyph = row.kind === 'unmanaged' ? null : nodeGlyph(row.state);
            return (
              <li
                key={row.id}
                className="topo-impact__row"
                data-testid="topo-impact-node"
                data-id={row.id}
                data-kind={row.kind}
                data-state={row.state}
              >
                <span
                  className={`topo-panel__state topo-panel__state--${nodeTone(row.state)}`}
                  aria-hidden="true"
                >
                  {glyph ?? NO_STATE_GLYPH}
                </span>
                <span className="topo-impact__name">
                  {row.kind === 'device' ? (
                    <Link to={devicePath(row.id)}>
                      <SafeText value={row.name} />
                    </Link>
                  ) : (
                    <SafeText value={row.name} />
                  )}
                </span>
                <span className="topo-impact__why">
                  {row.kind === 'unmanaged'
                    ? t('topology:topologyEditor.impact.unmanaged')
                    : words.nodeState(row.state)}
                  {' · '}
                  {t(`topology:topologyEditor.impact.reason.${row.reason}`)}
                </span>
              </li>
            );
          })}
        </ul>
      )}
      {rows.length > IMPACT_LIST_ROWS ? (
        <button
          type="button"
          className="control-button control-button--ghost"
          onClick={() => {
            onAll(!all);
          }}
          data-testid="topo-impact-more"
        >
          {all
            ? t('topology:topologyEditor.impact.fewer')
            : t('topology:topologyEditor.impact.all', { count: rows.length })}
        </button>
      ) : null}
    </>
  );
}
