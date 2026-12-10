// SPDX-License-Identifier: Apache-2.0
//
// The floor plan of a server room (docs/25 §3.1, §3.3, ADR-0011 C-322): the room grid with its
// racks (name, state colour and glyph, down and warning badges, a bar on the side the front faces)
// and structures (grey with a label; an aisle is its label only). Names and labels are drawn with
// SafeSvgText (one text node, SEC-131). A rack is a button: click, Enter or Space selects it (the
// rack elevation opens beside the plan). In edit mode racks and structures are dragged cell by cell
// (a preview shows where they land and whether they fit: outside the room and overlaps are refused
// before the server is asked), moved with the arrow keys and turned with R.
import { useEffect, useRef, useState, type KeyboardEvent, type PointerEvent } from 'react';
import { useTranslation } from 'react-i18next';

import { SafeSvgText } from '../../components/SafeSvgText';

import { structureName } from './editorText';
import {
  cellSize,
  frontMarker,
  healthGlyph,
  moveTo,
  nudge,
  placeProblem,
  rotateRack,
  type FloorItem,
  type FloorRack,
  type PlaceProblem,
  type Room,
} from './model/floor';

export interface FloorPlanProps {
  readonly room: Room;
  readonly items: readonly FloorItem[];
  readonly selectedId?: string | null;
  readonly onSelect?: (item: FloorItem) => void;
  readonly editable?: boolean;
  /** A moved or turned item (already checked against the room and the other items). */
  readonly onChange?: (item: FloorItem) => void;
  /** A move refused by the checks (outside, overlap or size), for the editor's message. */
  readonly onRefused?: (reason: PlaceProblem) => void;
  /** A rack to point out (find), drawn with a marker ring. */
  readonly foundId?: string | null;
  /** Largest cell size in px (a widget draws smaller). */
  readonly maxCell?: number;
  /** Height the plan may take (px); the width is the container's. */
  readonly maxHeight?: number;
  readonly label: string;
  /** Words of a rack's state for its accessible name (trusted text only). */
  readonly describeRack: (rack: FloorRack) => string;
  readonly 'data-testid'?: string;
}

const ARROWS: Readonly<Record<string, readonly [number, number]>> = {
  ArrowLeft: [-1, 0],
  ArrowRight: [1, 0],
  ArrowUp: [0, -1],
  ArrowDown: [0, 1],
};

/** Element ids of a rack's name and state words (its accessible name). */
function rackIds(testId: string, index: number): { readonly name: string; readonly state: string } {
  return {
    name: `${testId}-rack-${String(index)}`,
    state: `${testId}-rack-state-${String(index)}`,
  };
}

/** The badges of a rack: down and warning counts with their glyphs. */
export function rackBadges(rack: Pick<FloorRack, 'down' | 'warning'>): string {
  const parts: string[] = [];
  if (rack.down > 0) parts.push(`✕${String(rack.down)}`);
  if (rack.warning > 0) parts.push(`!${String(rack.warning)}`);
  return parts.join(' ');
}

function capture(element: Element, pointerId: number): void {
  const target = element as Partial<Pick<Element, 'setPointerCapture'>>;
  target.setPointerCapture?.call(element, pointerId);
}

export function FloorPlan({
  room,
  items,
  selectedId = null,
  onSelect,
  editable = false,
  onChange,
  onRefused,
  foundId = null,
  maxCell = 56,
  maxHeight = 520,
  label,
  describeRack,
  'data-testid': testId = 'floor-plan',
}: FloorPlanProps) {
  const { t } = useTranslation(['common', 'topology']);
  const box = useRef<HTMLDivElement>(null);
  const [width, setWidth] = useState(900);
  const [preview, setPreview] = useState<{ id: string; x: number; y: number; ok: boolean } | null>(
    null,
  );
  const drag = useRef<{
    item: FloorItem;
    pointer: number;
    startX: number;
    startY: number;
    moved: boolean;
  } | null>(null);

  useEffect(() => {
    const element = box.current;
    if (element === null) return undefined;
    if (element.clientWidth > 0) setWidth(element.clientWidth);
    if (typeof ResizeObserver !== 'function') return undefined;
    const observer = new ResizeObserver(() => {
      if (element.clientWidth > 0) setWidth(element.clientWidth);
    });
    observer.observe(element);
    return () => {
      observer.disconnect();
    };
  }, []);

  const cell = cellSize(room, width - 32, maxHeight - 32, 12, maxCell);
  const planW = room.cols * cell;
  const planH = room.rows * cell;
  const pad = 16;

  const onItemDown = (item: FloorItem) => (event: PointerEvent<SVGGElement>) => {
    if (event.button !== 0) return;
    drag.current = {
      item,
      pointer: event.pointerId,
      startX: event.clientX,
      startY: event.clientY,
      moved: false,
    };
    if (editable) capture(event.currentTarget, event.pointerId);
  };
  const onItemMove = (event: PointerEvent<SVGGElement>): void => {
    const d = drag.current;
    if (d === null || d.pointer !== event.pointerId || !editable) return;
    const dx = Math.round((event.clientX - d.startX) / cell);
    const dy = Math.round((event.clientY - d.startY) / cell);
    if (!d.moved && dx === 0 && dy === 0) return;
    d.moved = true;
    const x = d.item.x + dx;
    const y = d.item.y + dy;
    const ok = placeProblem({ ...d.item, x, y }, room, items, d.item.id) === null;
    setPreview({ id: d.item.id, x, y, ok });
  };
  const onItemUp = (event: PointerEvent<SVGGElement>): void => {
    const d = drag.current;
    if (d === null || d.pointer !== event.pointerId) return;
    drag.current = null;
    const p = preview;
    setPreview(null);
    if (!d.moved) {
      onSelect?.(d.item);
      return;
    }
    if (p === null || (p.x === d.item.x && p.y === d.item.y)) return;
    const moved = moveTo(d.item, p.x, p.y, room, items);
    if (moved === null) {
      onRefused?.(placeProblem({ ...d.item, x: p.x, y: p.y }, room, items, d.item.id) ?? 'overlap');
    } else {
      onChange?.(moved);
    }
  };
  const onItemKey = (item: FloorItem) => (event: KeyboardEvent<SVGGElement>) => {
    if (event.key === 'Enter' || event.key === ' ') {
      event.preventDefault();
      onSelect?.(item);
      return;
    }
    if (!editable) return;
    if (event.key === 'r' || event.key === 'R') {
      if (item.kind !== 'rack') return;
      event.preventDefault();
      const turned = rotateRack(item, room, items);
      if (turned === null) onRefused?.('overlap');
      else onChange?.(turned);
      return;
    }
    const step = ARROWS[event.key];
    if (step === undefined) return;
    event.preventDefault();
    const moved = nudge(item, event.key, room, items);
    if (moved !== null) {
      onChange?.(moved);
      return;
    }
    const target = { ...item, x: item.x + step[0], y: item.y + step[1] };
    onRefused?.(placeProblem(target, room, items, item.id) ?? 'overlap');
  };

  const racks = items.filter((i): i is FloorRack => i.kind === 'rack');
  const structures = items.filter((i) => i.kind === 'structure');
  const ordered = [...racks].sort((a, b) => a.y - b.y || a.x - b.x);

  return (
    <div
      ref={box}
      className={`floor-plan${editable ? ' floor-plan--editing' : ''}`}
      role="group"
      aria-label={label}
      data-testid={testId}
    >
      <svg
        className="floor-plan__svg"
        width={planW + pad * 2}
        height={planH + pad * 2}
        viewBox={`0 0 ${String(planW + pad * 2)} ${String(planH + pad * 2)}`}
        data-cell={cell}
      >
        <g transform={`translate(${String(pad)} ${String(pad)})`}>
          <rect className="floor-plan__room" x={0} y={0} width={planW} height={planH} rx={4} />
          <g className="floor-plan__grid" aria-hidden="true">
            {Array.from({ length: room.cols - 1 }, (_, i) => (
              <line
                key={`c${String(i)}`}
                x1={(i + 1) * cell}
                y1={0}
                x2={(i + 1) * cell}
                y2={planH}
              />
            ))}
            {Array.from({ length: room.rows - 1 }, (_, i) => (
              <line
                key={`r${String(i)}`}
                x1={0}
                y1={(i + 1) * cell}
                x2={planW}
                y2={(i + 1) * cell}
              />
            ))}
          </g>
          {structures.map((s) => {
            const x = (preview?.id === s.id ? preview.x : s.x) * cell;
            const y = (preview?.id === s.id ? preview.y : s.y) * cell;
            const aisle = s.structure === 'aisle';
            return (
              <g
                key={s.id}
                className={`floor-structure floor-structure--${s.structure}${preview?.id === s.id && !preview.ok ? ' floor-item--refused' : ''}`}
                transform={`translate(${String(x)} ${String(y)})`}
                data-testid="floor-structure"
                data-kind={s.structure}
                data-place={`${String(s.x)},${String(s.y)},${String(s.w)},${String(s.h)}`}
                {...(editable
                  ? {
                      role: 'button',
                      tabIndex: 0,
                      'aria-label': structureName(t, s.structure),
                      onPointerDown: onItemDown(s),
                      onPointerMove: onItemMove,
                      onPointerUp: onItemUp,
                      onKeyDown: onItemKey(s),
                    }
                  : {})}
              >
                {aisle ? null : (
                  <rect width={s.w * cell - 4} height={s.h * cell - 4} x={2} y={2} rx={3} />
                )}
                <SafeSvgText
                  className="floor-structure__label"
                  x={(s.w * cell) / 2}
                  y={(s.h * cell) / 2}
                  textAnchor="middle"
                  dominantBaseline="central"
                  value={String(s.label) === '' ? structureName(t, s.structure) : s.label}
                  maxChars={Math.max(3, Math.floor((s.w * cell) / 7))}
                />
              </g>
            );
          })}
          {ordered.map((rack, index) => {
            const moving = preview?.id === rack.id;
            const x = (moving ? preview.x : rack.x) * cell;
            const y = (moving ? preview.y : rack.y) * cell;
            const marker = frontMarker(rack);
            const selected = rack.id === selectedId;
            const { name: nameId, state: stateId } = rackIds(testId, index);
            const glyph = healthGlyph(rack.health);
            return (
              <g
                key={rack.id}
                className={`floor-rack floor-rack--${rack.health}${selected ? ' floor-rack--selected' : ''}${moving && !preview.ok ? ' floor-item--refused' : ''}${rack.id === foundId ? ' floor-item--found' : ''}`}
                transform={`translate(${String(x)} ${String(y)})`}
                role="button"
                tabIndex={0}
                aria-labelledby={`${nameId} ${stateId}`}
                aria-pressed={selected}
                data-testid="floor-rack"
                data-id={rack.id}
                data-health={rack.health}
                data-facing={rack.facing}
                data-place={`${String(rack.x)},${String(rack.y)},${String(rack.w)},${String(rack.h)}`}
                data-found={rack.id === foundId ? 'true' : undefined}
                onPointerDown={onItemDown(rack)}
                onPointerMove={onItemMove}
                onPointerUp={onItemUp}
                onKeyDown={onItemKey(rack)}
              >
                <rect
                  className="floor-rack__body"
                  x={2}
                  y={2}
                  width={rack.w * cell - 4}
                  height={rack.h * cell - 4}
                  rx={3}
                />
                <line
                  className="floor-rack__front"
                  x1={marker.x1 * cell}
                  y1={marker.y1 * cell}
                  x2={marker.x2 * cell}
                  y2={marker.y2 * cell}
                />
                {glyph === '' ? null : (
                  <text
                    className="floor-rack__glyph"
                    x={rack.w * cell - 10}
                    y={12}
                    textAnchor="middle"
                    dominantBaseline="central"
                  >
                    {glyph}
                  </text>
                )}
                <SafeSvgText
                  id={nameId}
                  className="floor-rack__name"
                  x={(rack.w * cell) / 2}
                  y={(rack.h * cell) / 2}
                  textAnchor="middle"
                  dominantBaseline="central"
                  value={rack.name}
                  maxChars={Math.max(3, Math.floor((rack.w * cell - 8) / 7))}
                />
                {rack.down + rack.warning > 0 && cell >= 28 ? (
                  <text
                    className="floor-rack__badges"
                    x={(rack.w * cell) / 2}
                    y={rack.h * cell - 9}
                    textAnchor="middle"
                    data-testid="floor-rack-badges"
                  >
                    {rackBadges(rack)}
                  </text>
                ) : null}
                <text id={stateId} display="none">
                  {describeRack(rack)}
                </text>
              </g>
            );
          })}
        </g>
      </svg>
    </div>
  );
}
