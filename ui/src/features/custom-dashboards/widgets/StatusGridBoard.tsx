// SPDX-License-Identifier: Apache-2.0
//
// The status board of the `status_grid` widget (docs/25 §4.1, ADR-0011 C-322): a header with the
// count of each state and one tile per entity, problems first or by name, at most 500 tiles and
// "+n" for the rest. Each state has a colour, a glyph and its word (never colour alone, docs/25 §5);
// a tile is a link to the entity's screen whose text is "<name>, <state>" (the state word hidden
// but read). Names are collected strings (SafeText only, SEC-131).
import { useTranslation } from 'react-i18next';
import { Link } from 'react-router';

import { SafeText } from '../../../components/SafeText';

import {
  MAX_TILES,
  statusBoard,
  TILE_STATES,
  tileGlyph,
  tileTone,
  type StatusSort,
  type StatusTile,
  type TileState,
} from './statusGrid';

export interface StatusGridBoardProps {
  readonly tiles: readonly StatusTile[];
  readonly sort: StatusSort;
  /** Open alerts by tile id (shown as a count on the tile). */
  readonly alerts?: ReadonlyMap<string, number>;
  /**
   * Counts of every matching entity and how many the server did not send (GET /status-grid gives
   * at most 500 tiles); by default both come from `tiles`.
   */
  readonly counts?: Readonly<Record<TileState, number>>;
  readonly more?: number;
  /** The accessible name of the board ("Status of network devices"). */
  readonly label: string;
  readonly max?: number;
  readonly 'data-testid'?: string;
}

function tileClass(state: TileState): string {
  return `status-tile status-tile--${tileTone(state)} status-tile--${state}`;
}

/** The inside of a tile: glyph, name, the hidden state word and the open alerts. */
function TileContent({ tile, open }: { readonly tile: StatusTile; readonly open: number }) {
  const { t } = useTranslation(['common', 'dashboards']);
  return (
    <>
      <span aria-hidden="true" className="status-tile__glyph">
        {tileGlyph(tile.state)}
      </span>
      <span className="status-tile__name">
        <SafeText value={tile.name} />
      </span>
      <span className="visually-hidden">
        {t('dashboards:widget.statusGrid.stateSuffix', {
          state: t(`dashboards:widget.statusGrid.state.${tile.state}`),
        })}
      </span>
      {open > 0 ? ' ' : null}
      {open > 0 ? (
        <span className="status-tile__alerts" data-testid="status-tile-alerts">
          {t('dashboards:widget.statusGrid.alerts', { count: open })}
        </span>
      ) : null}
    </>
  );
}

function countClass(state: TileState): string {
  return `status-count status-count--${tileTone(state)}`;
}

export function StatusGridBoard({
  tiles,
  sort,
  alerts,
  counts,
  more = 0,
  label,
  max = MAX_TILES,
  'data-testid': testId = 'status-grid',
}: StatusGridBoardProps) {
  const { t } = useTranslation(['common', 'dashboards']);
  const local = statusBoard(tiles, sort, max);
  const board = {
    shown: local.shown,
    overflow: local.overflow + more,
    counts: counts ?? local.counts,
  };
  const stateWord = (state: TileState): string => t(`dashboards:widget.statusGrid.state.${state}`);
  return (
    <div className="status-grid" data-testid={testId}>
      <ul className="status-grid__counts" aria-label={t('dashboards:widget.statusGrid.counts')}>
        {TILE_STATES.filter((state) => state !== 'disabled' || board.counts.disabled > 0).map(
          (state) => (
            <li
              key={state}
              className={countClass(state)}
              data-testid="status-grid-count"
              data-state={state}
            >
              <span aria-hidden="true" className="status-count__glyph">
                {tileGlyph(state)}
              </span>
              <span className="status-count__value">{board.counts[state]}</span>
              <span className="status-count__word">{stateWord(state)}</span>
            </li>
          ),
        )}
      </ul>
      {board.shown.length === 0 ? (
        <p className="cdash-muted" data-testid="status-grid-empty">
          {t('dashboards:widget.statusGrid.empty')}
        </p>
      ) : (
        <ul className="status-grid__tiles" aria-label={label}>
          {board.shown.map((tile) => {
            const open = alerts?.get(tile.id) ?? 0;
            return (
              <li key={tile.id} className="status-grid__slot">
                {tile.href === null ? (
                  <span
                    className={tileClass(tile.state)}
                    data-testid="status-tile"
                    data-id={tile.id}
                    data-state={tile.state}
                  >
                    <TileContent tile={tile} open={open} />
                  </span>
                ) : (
                  <Link
                    to={tile.href}
                    className={tileClass(tile.state)}
                    data-testid="status-tile"
                    data-id={tile.id}
                    data-state={tile.state}
                  >
                    <TileContent tile={tile} open={open} />
                  </Link>
                )}
              </li>
            );
          })}
        </ul>
      )}
      {board.overflow > 0 ? (
        <p className="cdash-muted" data-testid="status-grid-more">
          {t('dashboards:widget.statusGrid.more', { count: board.overflow })}
        </p>
      ) : null}
    </div>
  );
}
