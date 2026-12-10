// SPDX-License-Identifier: Apache-2.0
//
// The rack elevation (docs/25 §3.2, §3.3, ADR-0011 C-322): the front and rear columns side by side
// (or one of them) with the unit numbers in the rack's numbering (bottom up or top down); a `full`
// item spans both columns at the same height. An item block shows its name (entity name or label,
// SafeSvgText: one text node, SEC-131), a state band on the left with its glyph (never colour
// alone) and one line of key figures; an entity the viewer may not see is a "hidden" block without
// name, state or figures (SEC-132), an item whose entity was deleted says so with the last name.
// Items are buttons: click, Enter or Space selects one. In edit mode an item is dragged by units
// (a preview shows where it lands and whether it fits) or moved with the arrow keys; overlaps and
// the rack height are checked before the server is asked.
import { useRef, useState, type DragEvent, type KeyboardEvent, type PointerEvent } from 'react';
import { useTranslation } from 'react-i18next';

import { SafeSvgText } from '../../components/SafeSvgText';

import { figuresLine, figureWarns, type FigureLabels } from './model/figures';
import { healthGlyph } from './model/floor';
import {
  itemHealth,
  itemsOfSide,
  itemTitle,
  moveToUnit,
  mountProblem,
  nudgeUnit,
  startAtRow,
  topRow,
  uLabel,
  type Rack,
  type RackItem,
  type Side,
} from './model/rack';

export type RackFaces = 'both' | 'front' | 'rear';

export interface RackElevationProps {
  readonly rack: Rack;
  readonly items: readonly RackItem[];
  readonly faces?: RackFaces;
  readonly selectedId?: string | null;
  readonly onSelect?: (item: RackItem) => void;
  readonly editable?: boolean;
  /** An item moved to another start unit (already checked). */
  readonly onMove?: (item: RackItem, uStart: number) => void;
  readonly onRefused?: (reason: 'size' | 'below' | 'above' | 'overlap') => void;
  /** Height of one unit row in px. */
  readonly unitPx?: number;
  /** Width of one column in px. */
  readonly columnPx?: number;
  readonly figureLabels: FigureLabels;
  /** An item to point out (find), drawn with a marker ring. */
  readonly foundId?: string | null;
  /**
   * Something dropped on the elevation (an unplaced entity, a device type): the unit row under the
   * pointer (0 = top row) and the column. Without it the elevation takes no drops.
   */
  readonly onDropAt?: (row: number, side: Side, transfer: DataTransfer) => void;
  readonly 'data-testid'?: string;
}

/** Element ids of an item's name and state words in one column (its accessible name). */
function itemIds(
  testId: string,
  side: Side,
  id: string,
): { readonly name: string; readonly state: string } {
  const name = `${testId}-${side}-${id}`;
  return { name, state: `${name}-state` };
}

function capture(element: Element, pointerId: number): void {
  const target = element as Partial<Pick<Element, 'setPointerCapture'>>;
  target.setPointerCapture?.call(element, pointerId);
}

const LABEL_COL = 30;
const HEAD = 22;
const GAP = 18;

export function RackElevation({
  rack,
  items,
  faces = 'both',
  selectedId = null,
  onSelect,
  editable = false,
  onMove,
  onRefused,
  unitPx = 16,
  columnPx = 230,
  figureLabels,
  foundId = null,
  onDropAt,
  'data-testid': testId = 'rack-elevation',
}: RackElevationProps) {
  const { t } = useTranslation(['common', 'topology']);
  const sides: readonly Side[] = faces === 'both' ? ['front', 'rear'] : [faces];
  const [preview, setPreview] = useState<{ id: string; uStart: number; ok: boolean } | null>(null);
  const drag = useRef<{ item: RackItem; pointer: number; startY: number; moved: boolean } | null>(
    null,
  );
  const height = rack.uHeight * unitPx;
  const width = LABEL_COL + sides.length * columnPx + (sides.length - 1) * GAP + LABEL_COL;

  const onDown = (item: RackItem) => (event: PointerEvent<SVGGElement>) => {
    if (event.button !== 0) return;
    drag.current = { item, pointer: event.pointerId, startY: event.clientY, moved: false };
    if (editable) capture(event.currentTarget, event.pointerId);
  };
  const onDrag = (event: PointerEvent<SVGGElement>): void => {
    const d = drag.current;
    if (d === null || d.pointer !== event.pointerId || !editable) return;
    const rows = Math.round((event.clientY - d.startY) / unitPx);
    if (!d.moved && rows === 0) return;
    d.moved = true;
    const top = topRow(d.item.uStart, d.item.uSize, rack.uHeight, rack.numbering) + rows;
    const uStart = startAtRow(top, d.item.uSize, rack.uHeight, rack.numbering);
    const ok = mountProblem({ ...d.item, uStart }, rack, items, d.item.id) === null;
    setPreview({ id: d.item.id, uStart, ok });
  };
  const onUp = (event: PointerEvent<SVGGElement>): void => {
    const d = drag.current;
    if (d === null || d.pointer !== event.pointerId) return;
    drag.current = null;
    const p = preview;
    setPreview(null);
    if (!d.moved) {
      onSelect?.(d.item);
      return;
    }
    if (p === null || p.uStart === d.item.uStart) return;
    const moved = moveToUnit(d.item, p.uStart, rack, items);
    if (moved === null) {
      onRefused?.(
        mountProblem({ ...d.item, uStart: p.uStart }, rack, items, d.item.id) ?? 'overlap',
      );
    } else {
      onMove?.(d.item, moved.uStart);
    }
  };
  const onKey = (item: RackItem) => (event: KeyboardEvent<SVGGElement>) => {
    if (event.key === 'Enter' || event.key === ' ') {
      event.preventDefault();
      onSelect?.(item);
      return;
    }
    if (!editable || (event.key !== 'ArrowUp' && event.key !== 'ArrowDown')) return;
    event.preventDefault();
    const moved = nudgeUnit(item, event.key, rack, items);
    if (moved === null) onRefused?.('overlap');
    else onMove?.(item, moved.uStart);
  };

  const columnX = (side: Side): number =>
    LABEL_COL + (sides.indexOf(side) === 1 ? columnPx + GAP : 0);

  const dropProps =
    onDropAt === undefined
      ? {}
      : {
          onDragOver: (event: DragEvent<SVGSVGElement>) => {
            event.preventDefault();
          },
          onDrop: (event: DragEvent<SVGSVGElement>) => {
            event.preventDefault();
            const box = event.currentTarget.getBoundingClientRect();
            const measured = Math.floor((event.clientY - box.top - HEAD) / unitPx);
            const row = Number.isFinite(measured) ? measured : 0;
            const x = event.clientX - box.left;
            const side: Side =
              sides.length === 2 && x >= columnX(sides[1] ?? 'rear')
                ? (sides[1] ?? 'rear')
                : (sides[0] ?? 'front');
            onDropAt(Math.max(0, Math.min(rack.uHeight - 1, row)), side, event.dataTransfer);
          },
        };

  return (
    <div className="rack-elevation" data-testid={testId} data-numbering={rack.numbering}>
      <svg
        className="rack-elevation__svg"
        width={width}
        height={height + HEAD + 8}
        viewBox={`0 0 ${String(width)} ${String(height + HEAD + 8)}`}
        role="group"
        aria-label={t('topology:rack.elevationLabel', { height: rack.uHeight })}
        {...dropProps}
      >
        {sides.map((side) => (
          <text
            key={`h-${side}`}
            className="rack-elevation__head"
            x={columnX(side) + columnPx / 2}
            y={14}
            textAnchor="middle"
          >
            {t(`topology:rack.side.${side}`)}
          </text>
        ))}
        <g transform={`translate(0 ${String(HEAD)})`}>
          {sides.map((side) => (
            <rect
              key={`frame-${side}`}
              className="rack-elevation__frame"
              x={columnX(side)}
              y={0}
              width={columnPx}
              height={height}
            />
          ))}
          {Array.from({ length: rack.uHeight }, (_, row) => (
            <g key={`u-${String(row)}`} className="rack-elevation__unit" aria-hidden="true">
              <line x1={LABEL_COL} x2={width - LABEL_COL} y1={row * unitPx} y2={row * unitPx} />
              {unitPx >= 10 || row % 2 === 0 ? (
                <>
                  <text
                    x={LABEL_COL - 4}
                    y={row * unitPx + unitPx / 2}
                    textAnchor="end"
                    dominantBaseline="central"
                  >
                    {uLabel(row, rack.uHeight, rack.numbering)}
                  </text>
                  <text
                    x={width - LABEL_COL + 4}
                    y={row * unitPx + unitPx / 2}
                    dominantBaseline="central"
                  >
                    {uLabel(row, rack.uHeight, rack.numbering)}
                  </text>
                </>
              ) : null}
            </g>
          ))}
          {sides.flatMap((side) =>
            itemsOfSide(items, side, rack).map((item) => {
              const moving = preview?.id === item.id;
              const uStart = moving ? preview.uStart : item.uStart;
              const top = topRow(uStart, item.uSize, rack.uHeight, rack.numbering);
              const y = top * unitPx;
              const h = item.uSize * unitPx;
              const health = itemHealth(item);
              const title = itemTitle(item);
              const glyph = healthGlyph(health);
              const figures =
                item.entity === null || item.hidden
                  ? ''
                  : figuresLine(item.entity.figures, figureLabels);
              const warn = item.entity?.figures.some(figureWarns) ?? false;
              const selected = item.id === selectedId;
              const { name: nameId, state: stateId } = itemIds(testId, side, item.id);
              const x = columnX(side);
              return (
                <g
                  key={`${side}-${item.id}`}
                  className={`rack-item rack-item--${health} rack-item--${item.kind}${item.hidden ? ' rack-item--hidden' : ''}${item.deleted ? ' rack-item--deleted' : ''}${selected ? ' rack-item--selected' : ''}${moving && !preview.ok ? ' rack-item--refused' : ''}${item.id === foundId ? ' rack-item--found' : ''}`}
                  transform={`translate(${String(x)} ${String(y)})`}
                  role="button"
                  tabIndex={side === 'rear' && item.face === 'full' ? -1 : 0}
                  aria-labelledby={`${nameId} ${stateId}`}
                  aria-pressed={selected}
                  data-testid="rack-item"
                  data-id={item.id}
                  data-side={side}
                  data-u-start={item.uStart}
                  data-u-size={item.uSize}
                  data-health={health}
                  data-found={item.id === foundId ? 'true' : undefined}
                  onPointerDown={onDown(item)}
                  onPointerMove={onDrag}
                  onPointerUp={onUp}
                  onKeyDown={onKey(item)}
                >
                  <rect
                    className="rack-item__body"
                    x={1}
                    y={1}
                    width={columnPx - 2}
                    height={h - 2}
                    rx={2}
                  />
                  <rect className="rack-item__band" x={1} y={1} width={14} height={h - 2} />
                  {glyph === '' ? null : (
                    <text
                      className="rack-item__glyph"
                      x={8}
                      y={Math.min(h / 2, 9)}
                      textAnchor="middle"
                      dominantBaseline="central"
                    >
                      {glyph}
                    </text>
                  )}
                  {title.kind === 'entity' || title.kind === 'label' ? (
                    <SafeSvgText
                      id={nameId}
                      className="rack-item__name"
                      x={20}
                      y={Math.min(h / 2, unitPx / 2 + 1)}
                      dominantBaseline="central"
                      value={title.name}
                      maxChars={Math.floor((columnPx - 26) / 7)}
                    />
                  ) : title.kind === 'deleted' ? (
                    <SafeSvgText
                      id={nameId}
                      className="rack-item__name rack-item__name--deleted"
                      x={20}
                      y={Math.min(h / 2, unitPx / 2 + 1)}
                      dominantBaseline="central"
                      value={title.name}
                      maxChars={Math.floor((columnPx - 26) / 7) - 10}
                    />
                  ) : (
                    <text
                      id={nameId}
                      className="rack-item__name"
                      x={20}
                      y={Math.min(h / 2, unitPx / 2 + 1)}
                      dominantBaseline="central"
                    >
                      {title.kind === 'hidden'
                        ? t('topology:rack.hidden')
                        : t(`topology:rack.kind.${title.itemKind}`)}
                    </text>
                  )}
                  {title.kind === 'deleted' ? (
                    <text
                      className="rack-item__tag"
                      x={columnPx - 6}
                      y={Math.min(h / 2, unitPx / 2 + 1)}
                      textAnchor="end"
                      dominantBaseline="central"
                    >
                      {t('topology:rack.deleted')}
                    </text>
                  ) : null}
                  {figures !== '' && item.uSize >= 2 ? (
                    <text
                      className={`rack-item__figures${warn ? ' rack-item__figures--warn' : ''}`}
                      x={20}
                      y={unitPx + unitPx / 2}
                      dominantBaseline="central"
                      data-testid="rack-item-figures"
                    >
                      {figures}
                    </text>
                  ) : null}
                  <text id={stateId} display="none">
                    {[
                      t(`topology:health.${health}`),
                      t('topology:rack.units', {
                        start: item.uStart,
                        end: item.uStart + item.uSize - 1,
                      }),
                      t(`topology:rack.face.${item.face}`),
                      figures,
                    ]
                      .filter((s) => s !== '')
                      .join(', ')}
                  </text>
                </g>
              );
            }),
          )}
        </g>
      </svg>
    </div>
  );
}
