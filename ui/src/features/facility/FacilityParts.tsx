// SPDX-License-Identifier: Apache-2.0
//
// Parts of the facility screens (docs/25 §3, ADR-0011 C-322): the tree of sites and rooms (each room
// with its state glyph and word, its rack count and the down / warning counts, a plain link), the
// state line of a room or rack header, and the panel of one mounted item (what it is monitored as,
// with a link to its screen, the units and side it occupies, its key figures and notes, the ports of
// a network device). Names, labels and notes are collected or typed text: SafeText only (SEC-131);
// an item the viewer may not see shows no name, state or figures (SEC-132).
import type { ReactNode } from 'react';
import { useTranslation } from 'react-i18next';
import { Link } from 'react-router';

import type { Untrusted } from '../../api/untrusted';
import { SafeText } from '../../components/SafeText';
import { entityScreenPath, facilityRoomPath } from '../network/paths';

import { useFigureLabels } from './labels';
import { figureText, figureWarns } from './model/figures';
import { healthGlyph, healthTone, type Health } from './model/floor';
import { itemHealth, itemTitle, type RackItem } from './model/rack';

import './facility.css';

/** A room of the tree. */
export interface TreeRoom {
  readonly id: string;
  readonly name: Untrusted;
  readonly health: Health;
  readonly racks: number;
  readonly down: number;
  readonly warning: number;
}

/** A site of the tree. */
export interface TreeSite {
  readonly id: string;
  readonly name: Untrusted;
  readonly rooms: readonly TreeRoom[];
}

/** The state word of a health (translated). */
export function useHealthWord(): (health: Health) => string {
  const { t } = useTranslation(['common', 'topology']);
  return (health) => t(`topology:health.${health}`);
}

/** A state glyph and word with its tone (never colour alone). */
export function HealthMark({
  health,
  'data-testid': testId,
}: {
  readonly health: Health;
  readonly 'data-testid'?: string;
}) {
  const word = useHealthWord();
  const glyph = healthGlyph(health);
  return (
    <span
      className={`facility-health facility-health--${healthTone(health)}`}
      data-state={health}
      data-testid={testId}
    >
      {glyph === '' ? null : <span aria-hidden="true">{glyph}</span>} {word(health)}
    </span>
  );
}

export interface SiteTreeProps {
  readonly sites: readonly TreeSite[];
  readonly selectedRoom: string | null;
  /** The address of a room (the overview's `?room=`, or the room screen). */
  readonly roomHref?: (roomId: string) => string;
  /** Site actions (settings, add room) for editors. */
  readonly siteActions?: (site: TreeSite) => ReactNode;
}

export function SiteTree({
  sites,
  selectedRoom,
  roomHref = facilityRoomPath,
  siteActions,
}: SiteTreeProps) {
  const { t } = useTranslation(['common', 'topology']);
  return (
    <ul
      className="facility-tree"
      aria-label={t('topology:facility.page.sites')}
      data-testid="facility-tree"
    >
      {sites.map((site) => (
        <li
          key={site.id}
          className="facility-tree__site"
          data-testid="facility-site"
          data-id={site.id}
        >
          <div className="facility-tree__site-head">
            <span className="facility-tree__site-name">
              <SafeText value={site.name} />
            </span>
            {siteActions?.(site)}
          </div>
          <ul className="facility-tree__rooms">
            {site.rooms.map((room) => {
              const current = room.id === selectedRoom;
              return (
                <li key={room.id}>
                  <Link
                    to={roomHref(room.id)}
                    className={`facility-tree__room${current ? ' facility-tree__room--current' : ''}`}
                    aria-current={current ? 'true' : undefined}
                    data-testid="facility-room-link"
                    data-id={room.id}
                    data-state={room.health}
                  >
                    <span className="facility-tree__room-name">
                      <SafeText value={room.name} />
                    </span>
                    <span className="facility-tree__room-meta">
                      <HealthMark health={room.health} />
                      <span className="facility-tree__count">
                        {t('topology:facility.page.racks', { count: room.racks })}
                      </span>
                      {room.down > 0 ? (
                        <span className="facility-tree__count facility-tree__count--down">
                          {t('topology:rack.downCount', { count: room.down })}
                        </span>
                      ) : null}
                      {room.warning > 0 ? (
                        <span className="facility-tree__count facility-tree__count--warn">
                          {t('topology:rack.warningCount', { count: room.warning })}
                        </span>
                      ) : null}
                    </span>
                  </Link>
                </li>
              );
            })}
          </ul>
        </li>
      ))}
    </ul>
  );
}

export interface ItemPanelProps {
  readonly item: RackItem;
  /** The unit numbers the item spans, as shown on the rack ("U12 to U13"). */
  readonly units: string;
  /** The ports of a network device (rendered by the container), null otherwise. */
  readonly ports?: ReactNode;
  readonly actions?: ReactNode;
}

export function ItemPanel({ item, units, ports, actions }: ItemPanelProps) {
  const { t } = useTranslation(['common', 'topology']);
  const labels = useFigureLabels();
  const title = itemTitle(item);
  const health = itemHealth(item);
  const href =
    item.entity === null || item.hidden ? null : entityScreenPath(item.entity.kind, item.entity.id);
  return (
    <section
      className="facility-item"
      aria-labelledby="facility-item-title"
      data-testid="facility-item"
      data-id={item.id}
    >
      <h3 id="facility-item-title" className="facility-item__title">
        {title.kind === 'hidden' ? (
          t('topology:rack.hidden')
        ) : title.kind === 'kind' ? (
          t(`topology:rack.kind.${title.itemKind}`)
        ) : title.name === null ? (
          t('topology:rack.deleted')
        ) : (
          <SafeText value={title.name} maxLines={2} />
        )}
      </h3>
      {item.hidden ? (
        <p className="ndm-muted" data-testid="facility-item-hidden">
          {t('topology:facility.item.hidden')}
        </p>
      ) : null}
      {item.deleted ? (
        <p className="ndm-muted" data-testid="facility-item-deleted">
          {t('topology:facility.item.deleted')}
        </p>
      ) : null}
      {item.entity === null || item.hidden ? null : (
        <HealthMark health={health} data-testid="facility-item-state" />
      )}
      <dl className="topo-panel__facts">
        <dt>{t('topology:facility.form.kind')}</dt>
        <dd>{t(`topology:rack.kind.${item.kind}`)}</dd>
        {item.entity === null ? null : (
          <>
            <dt>{t('topology:facility.item.entity')}</dt>
            <dd>{t(`topology:facility.item.kinds.${item.entity.kind}`)}</dd>
          </>
        )}
        <dt>{t('topology:facility.item.units')}</dt>
        <dd data-testid="facility-item-units">{units}</dd>
        <dt>{t('topology:facility.item.face')}</dt>
        <dd>{t(`topology:rack.face.${item.face}`)}</dd>
        {item.entity === null || item.entity.figures.length === 0 ? null : (
          <>
            <dt>{t('topology:facility.item.figures')}</dt>
            <dd>
              <ul className="facility-item__figures" data-testid="facility-item-figures">
                {item.entity.figures.map((figure) => {
                  const text = figureText(figure, labels);
                  return text === null ? null : (
                    <li
                      key={figure.key}
                      className={figureWarns(figure) ? 'facility-item__figure--warn' : undefined}
                    >
                      {figureWarns(figure) ? <span aria-hidden="true">! </span> : null}
                      {text}
                    </li>
                  );
                })}
              </ul>
            </dd>
          </>
        )}
        {item.notes === null || String(item.notes) === '' ? null : (
          <>
            <dt>{t('topology:facility.item.notes')}</dt>
            <dd>
              <SafeText value={item.notes} maxLines={4} />
            </dd>
          </>
        )}
      </dl>
      <div className="topo-panel__actions">
        {href === null ? null : (
          <Link
            className="control-button control-button--primary"
            to={href}
            data-testid="facility-item-open"
          >
            {t('topology:facility.item.open')}
          </Link>
        )}
        {actions}
      </div>
      {ports === undefined || ports === null ? null : (
        <div className="facility-item__ports">
          <h4>{t('topology:facility.item.ports')}</h4>
          {ports}
        </div>
      )}
    </section>
  );
}
