// SPDX-License-Identifier: Apache-2.0
//
// The floor plan editor's canvas (docs/26 4.3, 4.4, ADR-0011 C-328): the room grid with the
// draft's racks and structures, the selection, resize handles on a single selected object and the
// previews of a drag, a marquee, a drawn rectangle or a rack row (red, hatched and marked "!" where
// it cannot go: never colour alone). The canvas is one focus stop (role "grid", described as a
// floor plan): a cell cursor moves with the arrow keys while nothing is selected; with a selection
// the arrows move it (Shift: 5 cells); Enter or Space selects what is under the cursor (Shift
// adds), and with a drawing tool Enter sets the first corner, the arrows stretch the rectangle and
// Enter draws it;
// R turns, Delete removes, Ctrl+A selects all, Esc cancels a drag or clears the selection. Copy,
// paste, duplicate, undo and redo are the editor's (onCommand). A live region says where the
// cursor is. Names and labels are drawn with SafeSvgText (SEC-131).
import { useEffect, useId, useRef, useState, type KeyboardEvent, type PointerEvent } from 'react';
import { useTranslation } from 'react-i18next';

import { SafeSvgText } from '../../components/SafeSvgText';

import { structureName } from './editorText';
import {
  itemsAtCell,
  keysInRect,
  moveItems,
  problemAt,
  type DraftItem,
  type RoomDraft,
} from './model/draft';
import {
  cellSize,
  frontMarker,
  healthGlyph,
  type Facing,
  type Rect,
  type StructureKind,
} from './model/floor';

export type EditorTool = 'select' | 'rack' | 'row' | StructureKind;

/** An object a tool would add (row tool, drawn rectangle), with why it cannot go there. */
export interface PreviewItem extends Rect {
  readonly kind: 'rack' | 'structure';
  readonly name?: string;
  readonly structure?: StructureKind;
  readonly facing?: Facing;
  readonly problem: string | null;
}

export type SelectMode = 'replace' | 'toggle' | 'add';

export type EditorCommand = 'rotate' | 'delete' | 'selectAll' | 'clear';

export interface FloorEditorProps {
  readonly draft: RoomDraft;
  readonly selection: ReadonlySet<string>;
  readonly tool: EditorTool;
  /** Why an object is marked (a local layout problem or a server refusal), by key. */
  readonly problems: ReadonlyMap<string, string>;
  /** Objects a tool would add (the rack row tool's preview). */
  readonly preview: readonly PreviewItem[];
  /** The object to point out (find). */
  readonly foundKey?: string | null;
  readonly onSelect: (keys: readonly string[], mode: SelectMode) => void;
  readonly onMove: (keys: readonly string[], dx: number, dy: number) => void;
  readonly onResize: (key: string, rect: Rect) => void;
  /** A rectangle drawn with a structure or rack tool. */
  readonly onDraw: (rect: Rect) => void;
  /** The row tool: a click (to = from) or a drag from one cell to another. */
  readonly onRowLine: (from: Cell, to: Cell) => void;
  readonly onCommand: (command: EditorCommand) => void;
  readonly label: string;
  /** Words of a rack's state (trusted). */
  readonly describe: (item: DraftItem) => string;
  readonly 'data-testid'?: string;
}

export interface Cell {
  readonly x: number;
  readonly y: number;
}

type Gesture =
  | {
      readonly kind: 'move';
      readonly keys: readonly string[];
      readonly from: Cell;
      readonly to: Cell;
    }
  | { readonly kind: 'marquee'; readonly from: Cell; readonly to: Cell; readonly mode: SelectMode }
  | { readonly kind: 'draw'; readonly from: Cell; readonly to: Cell }
  | { readonly kind: 'row'; readonly from: Cell; readonly to: Cell }
  | {
      readonly kind: 'resize';
      readonly key: string;
      readonly handle: readonly [number, number];
      readonly start: Rect;
      readonly from: Cell;
      readonly to: Cell;
    };

const ARROWS: Readonly<Record<string, readonly [number, number]>> = {
  ArrowLeft: [-1, 0],
  ArrowRight: [1, 0],
  ArrowUp: [0, -1],
  ArrowDown: [0, 1],
};

/** The eight resize handles: the direction each edge moves. */
const HANDLES: readonly (readonly [number, number])[] = [
  [-1, -1],
  [0, -1],
  [1, -1],
  [1, 0],
  [1, 1],
  [0, 1],
  [-1, 1],
  [-1, 0],
];

const PAD = 16;

/** The rectangle between two cells (both included). */
export function rectBetween(a: Cell, b: Cell): Rect {
  return {
    x: Math.min(a.x, b.x),
    y: Math.min(a.y, b.y),
    w: Math.abs(a.x - b.x) + 1,
    h: Math.abs(a.y - b.y) + 1,
  };
}

/** A rectangle resized by a handle moved (dx, dy) cells; never smaller than one cell. */
export function resized(
  start: Rect,
  handle: readonly [number, number],
  dx: number,
  dy: number,
): Rect {
  let { x, y, w, h } = start;
  if (handle[0] === 1) w = Math.max(1, start.w + dx);
  if (handle[0] === -1) {
    const left = Math.min(start.x + dx, start.x + start.w - 1);
    w = start.x + start.w - left;
    x = left;
  }
  if (handle[1] === 1) h = Math.max(1, start.h + dy);
  if (handle[1] === -1) {
    const top = Math.min(start.y + dy, start.y + start.h - 1);
    h = start.y + start.h - top;
    y = top;
  }
  return { x, y, w, h };
}

function capture(element: Element, pointerId: number): void {
  const target = element as Partial<Pick<Element, 'setPointerCapture'>>;
  target.setPointerCapture?.call(element, pointerId);
}

export function FloorEditor({
  draft,
  selection,
  tool,
  problems,
  preview,
  foundKey = null,
  onSelect,
  onMove,
  onResize,
  onDraw,
  onRowLine,
  onCommand,
  label,
  describe,
  'data-testid': testId = 'floor-editor',
}: FloorEditorProps) {
  const { t } = useTranslation(['common', 'topology']);
  const box = useRef<HTMLDivElement>(null);
  const svg = useRef<SVGSVGElement>(null);
  const helpId = useId();
  const [width, setWidth] = useState(900);
  const [gesture, setGesture] = useState<Gesture | null>(null);
  const [rawCursor, setCursor] = useState<Cell>({ x: 0, y: 0 });
  const [anchor, setAnchor] = useState<Cell | null>(null);
  const room = { cols: draft.room.cols, rows: draft.room.rows };
  // A cursor beyond a smaller grid comes back inside.
  const cursor: Cell =
    rawCursor.x < room.cols && rawCursor.y < room.rows
      ? rawCursor
      : { x: Math.min(rawCursor.x, room.cols - 1), y: Math.min(rawCursor.y, room.rows - 1) };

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

  const cell = cellSize(room, width - PAD * 2, 2000, 14, 44);
  const planW = room.cols * cell;
  const planH = room.rows * cell;

  const cellOf = (clientX: number, clientY: number): Cell => {
    const rect = svg.current?.getBoundingClientRect();
    const left = rect?.left ?? 0;
    const top = rect?.top ?? 0;
    const x = Math.floor((clientX - left - PAD) / cell);
    const y = Math.floor((clientY - top - PAD) / cell);
    return {
      x: Math.max(0, Math.min(room.cols - 1, x)),
      y: Math.max(0, Math.min(room.rows - 1, y)),
    };
  };

  const drawing = tool !== 'select' && tool !== 'row';
  const modeOf = (event: { shiftKey: boolean; ctrlKey: boolean; metaKey: boolean }): SelectMode =>
    event.ctrlKey || event.metaKey ? 'toggle' : event.shiftKey ? 'add' : 'replace';

  const onPlanDown = (event: PointerEvent<SVGSVGElement>): void => {
    if (event.button !== 0) return;
    const at = cellOf(event.clientX, event.clientY);
    setCursor(at);
    capture(event.currentTarget, event.pointerId);
    if (tool === 'row') {
      setGesture({ kind: 'row', from: at, to: at });
      return;
    }
    if (drawing) {
      setGesture({ kind: 'draw', from: at, to: at });
      return;
    }
    const target = (event.target as Element).closest('[data-handle]');
    const only = selection.size === 1 ? [...selection][0] : undefined;
    if (target !== null && only !== undefined) {
      const item = draft.items.find((i) => i.key === only);
      const handle = (target.getAttribute('data-handle') ?? '0,0').split(',').map(Number);
      if (item !== undefined) {
        setGesture({
          kind: 'resize',
          key: only,
          handle: [handle[0] ?? 0, handle[1] ?? 0],
          start: { x: item.x, y: item.y, w: item.w, h: item.h },
          from: at,
          to: at,
        });
        return;
      }
    }
    const hit = itemsAtCell(draft, at.x, at.y)[0];
    if (hit === undefined) {
      setGesture({ kind: 'marquee', from: at, to: at, mode: modeOf(event) });
      return;
    }
    const mode = modeOf(event);
    if (mode !== 'replace') {
      onSelect([hit.key], mode);
      return;
    }
    const keys = selection.has(hit.key) ? [...selection] : [hit.key];
    if (!selection.has(hit.key)) onSelect(keys, 'replace');
    setGesture({ kind: 'move', keys, from: at, to: at });
  };

  const onPlanMove = (event: PointerEvent<SVGSVGElement>): void => {
    if (gesture === null) return;
    const at = cellOf(event.clientX, event.clientY);
    if (at.x !== gesture.to.x || at.y !== gesture.to.y) setGesture({ ...gesture, to: at });
  };

  const finish = (g: Gesture): void => {
    switch (g.kind) {
      case 'move': {
        const dx = g.to.x - g.from.x;
        const dy = g.to.y - g.from.y;
        if (dx !== 0 || dy !== 0) onMove(g.keys, dx, dy);
        return;
      }
      case 'marquee': {
        const keys = keysInRect(draft, rectBetween(g.from, g.to));
        onSelect(keys, g.mode === 'replace' ? 'replace' : 'add');
        return;
      }
      case 'draw':
        onDraw(rectBetween(g.from, g.to));
        return;
      case 'row':
        onRowLine(g.from, g.to);
        return;
      case 'resize':
        onResize(g.key, resized(g.start, g.handle, g.to.x - g.from.x, g.to.y - g.from.y));
        return;
    }
  };

  const onPlanUp = (): void => {
    const g = gesture;
    setGesture(null);
    if (g !== null) finish(g);
  };

  const onKey = (event: KeyboardEvent<HTMLDivElement>): void => {
    const step = ARROWS[event.key];
    const mod = event.ctrlKey || event.metaKey;
    if (event.key === 'Escape') {
      if (gesture !== null || anchor !== null) {
        setGesture(null);
        setAnchor(null);
      } else {
        onCommand('clear');
      }
      event.preventDefault();
      return;
    }
    if (mod && event.key.toLowerCase() === 'a') {
      event.preventDefault();
      onCommand('selectAll');
      return;
    }
    if (mod || event.altKey) return;
    if (step !== undefined) {
      event.preventDefault();
      const n = event.shiftKey ? 5 : 1;
      if (selection.size > 0 && anchor === null && tool === 'select') {
        onMove([...selection], step[0] * n, step[1] * n);
        return;
      }
      setCursor((c) => ({
        x: Math.max(0, Math.min(room.cols - 1, c.x + step[0] * n)),
        y: Math.max(0, Math.min(room.rows - 1, c.y + step[1] * n)),
      }));
      return;
    }
    if (event.key === 'Enter' || event.key === ' ') {
      event.preventDefault();
      if (tool === 'row') {
        onRowLine(anchor ?? cursor, cursor);
        setAnchor(anchor === null ? cursor : null);
        return;
      }
      if (drawing) {
        if (anchor === null) {
          setAnchor(cursor);
        } else {
          onDraw(rectBetween(anchor, cursor));
          setAnchor(null);
        }
        return;
      }
      const hit = itemsAtCell(draft, cursor.x, cursor.y)[0];
      if (hit === undefined) onCommand('clear');
      else onSelect([hit.key], event.shiftKey ? 'toggle' : 'replace');
      return;
    }
    if (event.key === 'r' || event.key === 'R') {
      event.preventDefault();
      onCommand('rotate');
      return;
    }
    if (event.key === 'Delete' || event.key === 'Backspace') {
      event.preventDefault();
      onCommand('delete');
    }
  };

  // What a move gesture would do (the moved objects drawn where they land).
  const moving =
    gesture?.kind === 'move'
      ? { dx: gesture.to.x - gesture.from.x, dy: gesture.to.y - gesture.from.y }
      : null;
  const moveRefused =
    moving !== null && gesture?.kind === 'move' && (moving.dx !== 0 || moving.dy !== 0)
      ? !moveItems(draft, gesture.keys, moving.dx, moving.dy).ok
      : false;
  const resizing = gesture?.kind === 'resize' ? gesture : null;
  const resizeRect =
    resizing === null
      ? null
      : resized(
          resizing.start,
          resizing.handle,
          resizing.to.x - resizing.from.x,
          resizing.to.y - resizing.from.y,
        );
  const resizeItem = resizing === null ? null : draft.items.find((i) => i.key === resizing.key);
  const resizeProblem =
    resizeRect === null || resizeItem === undefined || resizeItem === null
      ? null
      : problemAt({ ...resizeRect, kind: resizeItem.kind }, draft, new Set([resizeItem.key]));
  const anchorRect = anchor !== null && drawing ? rectBetween(anchor, cursor) : null;
  const drawRect = gesture?.kind === 'draw' ? rectBetween(gesture.from, gesture.to) : anchorRect;
  const drawProblem =
    drawRect === null
      ? null
      : problemAt({ ...drawRect, kind: tool === 'rack' ? 'rack' : 'structure' }, draft);
  const marquee = gesture?.kind === 'marquee' ? rectBetween(gesture.from, gesture.to) : null;

  const at = itemsAtCell(draft, cursor.x, cursor.y)[0];
  const cursorText =
    at === undefined
      ? t('topology:facilityEditor.status.cell', { x: cursor.x, y: cursor.y })
      : t('topology:facilityEditor.status.cellItem', {
          x: cursor.x,
          y: cursor.y,
          name: at.kind === 'rack' ? String(at.name) : structureName(t, at.structure),
        });

  const structures = draft.items.filter((i) => i.kind === 'structure');
  const racks = draft.items.filter((i) => i.kind === 'rack');
  const only = selection.size === 1 ? draft.items.find((i) => selection.has(i.key)) : undefined;

  const placeOf = (item: DraftItem): Rect => {
    if (resizing !== null && resizeRect !== null && item.key === resizing.key) return resizeRect;
    if (moving !== null && gesture?.kind === 'move' && gesture.keys.includes(item.key)) {
      return { x: item.x + moving.dx, y: item.y + moving.dy, w: item.w, h: item.h };
    }
    return item;
  };
  const refusedNow = (item: DraftItem): boolean =>
    (resizing?.key === item.key && resizeProblem !== null) ||
    (gesture?.kind === 'move' && gesture.keys.includes(item.key) && moveRefused);

  const itemClass = (item: DraftItem, base: string): string => {
    const classes = [base];
    if (selection.has(item.key)) classes.push('floor-item--selected');
    if (problems.has(item.key)) classes.push('floor-item--problem');
    if (refusedNow(item)) classes.push('floor-item--refused');
    if (foundKey === item.key) classes.push('floor-item--found');
    if (item.id === null) classes.push('floor-item--new');
    return classes.join(' ');
  };

  const renderItem = (item: DraftItem) => {
    const r = placeOf(item);
    const w = r.w * cell;
    const h = r.h * cell;
    const problem = problems.get(item.key);
    const marked = problem !== undefined || refusedNow(item);
    if (item.kind === 'structure') {
      const text = String(item.label) === '' ? structureName(t, item.structure) : item.label;
      return (
        <g
          key={item.key}
          className={itemClass(item, `floor-structure floor-structure--${item.structure}`)}
          transform={`translate(${String(r.x * cell)} ${String(r.y * cell)})`}
          data-testid="editor-structure"
          data-key={item.key}
          data-place={`${String(item.x)},${String(item.y)},${String(item.w)},${String(item.h)}`}
          data-kind={item.structure}
          data-selected={selection.has(item.key)}
          data-problem={problem ?? ''}
        >
          <rect
            className="floor-structure__body"
            x={1}
            y={1}
            width={Math.max(1, w - 2)}
            height={Math.max(1, h - 2)}
            rx={2}
          />
          <SafeSvgText
            className="floor-structure__label"
            x={w / 2}
            y={h / 2}
            textAnchor="middle"
            dominantBaseline="central"
            value={text}
            maxChars={Math.max(2, Math.floor(w / 7))}
          />
          {marked ? (
            <text
              className="floor-item__mark"
              x={8}
              y={10}
              textAnchor="middle"
              dominantBaseline="central"
            >
              !
            </text>
          ) : null}
        </g>
      );
    }
    const marker = frontMarker({ w: r.w, h: r.h, facing: item.facing });
    const glyph = healthGlyph(item.health);
    return (
      <g
        key={item.key}
        className={itemClass(item, `floor-rack floor-rack--${item.health}`)}
        transform={`translate(${String(r.x * cell)} ${String(r.y * cell)})`}
        data-testid="editor-rack"
        data-key={item.key}
        data-place={`${String(item.x)},${String(item.y)},${String(item.w)},${String(item.h)}`}
        data-facing={item.facing}
        data-selected={selection.has(item.key)}
        data-problem={problem ?? ''}
      >
        <title>{describe(item)}</title>
        <rect className="floor-rack__body" x={2} y={2} width={w - 4} height={h - 4} rx={3} />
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
            x={w - 9}
            y={11}
            textAnchor="middle"
            dominantBaseline="central"
          >
            {glyph}
          </text>
        )}
        <SafeSvgText
          className="floor-rack__name"
          x={w / 2}
          y={h / 2}
          textAnchor="middle"
          dominantBaseline="central"
          value={item.name}
          maxChars={Math.max(2, Math.floor((w - 6) / 7))}
        />
        {marked ? (
          <text
            className="floor-item__mark"
            x={9}
            y={11}
            textAnchor="middle"
            dominantBaseline="central"
          >
            !
          </text>
        ) : null}
      </g>
    );
  };

  const ghost = (r: Rect, problem: string | null, key: string, text?: string) => (
    <g
      key={key}
      className={`floor-ghost${problem === null ? '' : ' floor-ghost--refused'}`}
      transform={`translate(${String(r.x * cell)} ${String(r.y * cell)})`}
      data-testid="editor-ghost"
      data-problem={problem ?? ''}
    >
      <rect
        x={1}
        y={1}
        width={Math.max(1, r.w * cell - 2)}
        height={Math.max(1, r.h * cell - 2)}
        rx={2}
      />
      {text === undefined ? null : (
        <SafeSvgText
          className="floor-ghost__label"
          x={(r.w * cell) / 2}
          y={(r.h * cell) / 2}
          textAnchor="middle"
          dominantBaseline="central"
          value={text}
          maxChars={Math.max(2, Math.floor((r.w * cell - 6) / 7))}
        />
      )}
      {problem === null ? null : (
        <text
          className="floor-item__mark"
          x={8}
          y={10}
          textAnchor="middle"
          dominantBaseline="central"
        >
          !
        </text>
      )}
    </g>
  );

  const handles =
    only === undefined || gesture !== null || tool !== 'select'
      ? null
      : HANDLES.map(([hx, hy]) => {
          const cx = (only.x + ((hx + 1) / 2) * only.w) * cell;
          const cy = (only.y + ((hy + 1) / 2) * only.h) * cell;
          return (
            <rect
              key={`${String(hx)},${String(hy)}`}
              className="floor-handle"
              x={cx - 4}
              y={cy - 4}
              width={8}
              height={8}
              data-handle={`${String(hx)},${String(hy)}`}
              data-testid="editor-handle"
            />
          );
        });

  const previewGhosts = preview.map((p, i) =>
    ghost(p, p.problem, `p${String(i)}`, p.kind === 'rack' ? p.name : undefined),
  );
  const drawGhost =
    drawRect === null
      ? null
      : ghost(drawRect, drawProblem, 'draw', tool === 'rack' ? undefined : structureName(t, tool));

  return (
    <div
      ref={box}
      className={`floor-editor floor-editor--${tool === 'select' ? 'select' : 'draw'}`}
      role="grid"
      aria-roledescription={t('topology:facilityEditor.plan.role')}
      aria-label={label}
      aria-describedby={helpId}
      tabIndex={0}
      onKeyDown={onKey}
      data-testid={testId}
      data-cursor={`${String(cursor.x)},${String(cursor.y)}`}
      data-cell={cell}
      data-pad={PAD}
    >
      <p id={helpId} className="visually-hidden">
        {t('topology:facilityEditor.plan.help')}
      </p>
      <p className="visually-hidden" aria-live="polite" data-testid="floor-editor-cursor">
        {cursorText}
      </p>
      <svg
        ref={svg}
        className="floor-editor__svg"
        width={planW + PAD * 2}
        height={planH + PAD * 2}
        viewBox={`0 0 ${String(planW + PAD * 2)} ${String(planH + PAD * 2)}`}
        aria-hidden="true"
        onPointerDown={onPlanDown}
        onPointerMove={onPlanMove}
        onPointerUp={onPlanUp}
        onPointerCancel={() => {
          setGesture(null);
        }}
      >
        <g transform={`translate(${String(PAD)} ${String(PAD)})`}>
          <rect className="floor-plan__room" x={0} y={0} width={planW} height={planH} rx={4} />
          <g className="floor-plan__grid">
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
          {structures.map(renderItem)}
          {racks.map(renderItem)}
          {previewGhosts}
          {drawGhost}
          {marquee === null ? null : (
            <rect
              className="floor-marquee"
              x={marquee.x * cell}
              y={marquee.y * cell}
              width={marquee.w * cell}
              height={marquee.h * cell}
              data-testid="editor-marquee"
            />
          )}
          {handles}
          <rect
            className={`floor-cursor${anchor === null ? '' : ' floor-cursor--anchored'}`}
            x={cursor.x * cell + 1}
            y={cursor.y * cell + 1}
            width={cell - 2}
            height={cell - 2}
            rx={2}
          />
        </g>
      </svg>
    </div>
  );
}
