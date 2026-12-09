// SPDX-License-Identifier: Apache-2.0
//
// The 12-column widget grid of a dashboard (docs/15 §9.14, §13.1): white cards on the canvas,
// placed by CSS grid lines. In edit mode a card is moved by dragging its title bar and resized by
// its corner handle (pointer events with pointer capture; the layout model in layout.ts clamps to
// the grid and pushes overlapped widgets down), and the keyboard does the same on a focused card:
// arrow keys move it one cell, Shift + arrow keys resize it, Delete removes it. Every change is
// announced in a polite live region. Widget titles are user text (SafeText).
import { useRef, useState, type KeyboardEvent, type PointerEvent, type ReactNode } from 'react';
import { useTranslation } from 'react-i18next';

import { SafeText } from '../../components/SafeText';

import type { Rect, Widget } from './definition';
import { applyKeyAction, cellsOf, keyAction, layoutRows, moveItem, resizeItem } from './layout';

/** Height of one grid row in px and the gap between cards (docs/15 §13.1: 12px between cards). */
export const ROW_PX = 148;
export const GAP_PX = 12;
/**
 * Card chrome: the header band (40, visual language v2 docs/15 §13.2), the gap under it (8), the
 * bottom padding (12) and the two borders (2).
 */
const CHROME_PX = 62;

/** Height in px a widget body has at `rows` rows. */
export function bodyHeight(rows: number): number {
  return rows * ROW_PX + (rows - 1) * GAP_PX - CHROME_PX;
}

interface Drag {
  readonly id: string;
  readonly mode: 'move' | 'resize';
  readonly startX: number;
  readonly startY: number;
  readonly origin: Rect;
  readonly widgets: readonly Widget[];
}

export interface DashboardGridProps {
  readonly widgets: readonly Widget[];
  readonly editing: boolean;
  /** The widget whose settings the side panel shows. */
  readonly selectedId: string | null;
  readonly onLayoutChange: (widgets: Widget[]) => void;
  readonly onSelect: (id: string) => void;
  readonly onRemove: (id: string) => void;
  /** Polite announcement of a layout change (already translated). */
  readonly announce: (message: string) => void;
  /** The title shown for a widget (its own, or its type's name). */
  readonly titleOf: (widget: Widget) => string;
  readonly typeLabel: (widget: Widget) => string;
  readonly renderBody: (widget: Widget, height: number) => ReactNode;
}

export function DashboardGrid({
  widgets,
  editing,
  selectedId,
  onLayoutChange,
  onSelect,
  onRemove,
  announce,
  titleOf,
  typeLabel,
  renderBody,
}: DashboardGridProps) {
  const { t } = useTranslation(['common', 'dashboards']);
  const gridRef = useRef<HTMLDivElement>(null);
  const [drag, setDrag] = useState<Drag | null>(null);
  const rows = Math.max(editing ? layoutRows(widgets) + 2 : layoutRows(widgets), 1);

  const pitches = (): { col: number; row: number } => {
    const element = gridRef.current;
    if (element === null) {
      return { col: 0, row: ROW_PX + GAP_PX };
    }
    const style = element.ownerDocument.defaultView?.getComputedStyle(element);
    const padding =
      (Number.parseFloat(style?.paddingLeft ?? '0') || 0) +
      (Number.parseFloat(style?.paddingRight ?? '0') || 0);
    const width = element.getBoundingClientRect().width - padding;
    return { col: (width + GAP_PX) / 12, row: ROW_PX + GAP_PX };
  };

  const describe = (
    widget: Rect & { readonly id: string },
    title: string,
    mode: 'move' | 'resize',
  ): string =>
    mode === 'move'
      ? t('dashboards:grid.moved', { title, x: widget.x + 1, y: widget.y + 1 })
      : t('dashboards:grid.resized', { title, w: widget.w, h: widget.h });

  const startDrag = (
    event: PointerEvent<HTMLElement>,
    widget: Widget,
    mode: 'move' | 'resize',
  ): void => {
    if (!editing || event.button !== 0) {
      return;
    }
    event.preventDefault();
    event.stopPropagation();
    event.currentTarget.setPointerCapture(event.pointerId);
    setDrag({
      id: widget.id,
      mode,
      startX: event.clientX,
      startY: event.clientY,
      origin: { x: widget.x, y: widget.y, w: widget.w, h: widget.h },
      widgets,
    });
  };

  const moveDrag = (event: PointerEvent<HTMLElement>): void => {
    if (drag === null) {
      return;
    }
    const pitch = pitches();
    const dx = cellsOf(event.clientX - drag.startX, pitch.col);
    const dy = cellsOf(event.clientY - drag.startY, pitch.row);
    const next =
      drag.mode === 'move'
        ? moveItem(drag.widgets, drag.id, drag.origin.x + dx, drag.origin.y + dy)
        : resizeItem(drag.widgets, drag.id, drag.origin.w + dx, drag.origin.h + dy);
    onLayoutChange(next);
  };

  const endDrag = (event: PointerEvent<HTMLElement>): void => {
    if (drag === null) {
      return;
    }
    if (event.currentTarget.hasPointerCapture(event.pointerId)) {
      event.currentTarget.releasePointerCapture(event.pointerId);
    }
    const widget = widgets.find((one) => one.id === drag.id);
    const o = drag.origin;
    if (
      widget !== undefined &&
      (widget.x !== o.x || widget.y !== o.y || widget.w !== o.w || widget.h !== o.h)
    ) {
      announce(describe(widget, titleOf(widget), drag.mode));
    }
    setDrag(null);
  };

  const onHandleKeyDown = (event: KeyboardEvent<HTMLElement>, widget: Widget): void => {
    if (!editing) {
      return;
    }
    if (event.key === 'Enter') {
      event.preventDefault();
      onSelect(widget.id);
      return;
    }
    const action = keyAction(event.key, event.shiftKey);
    if (action === null) {
      return;
    }
    event.preventDefault();
    if (action.kind === 'remove') {
      onRemove(widget.id);
      return;
    }
    const next = applyKeyAction(widgets, widget.id, action);
    const moved = next.find((one) => one.id === widget.id);
    onLayoutChange(next);
    if (moved !== undefined) {
      announce(describe(moved, titleOf(widget), action.kind === 'move' ? 'move' : 'resize'));
    }
  };

  return (
    <div
      ref={gridRef}
      className={`cdash-grid${editing ? ' cdash-grid--editing' : ''}`}
      style={{ gridTemplateRows: `repeat(${String(rows)}, ${String(ROW_PX)}px)` }}
      role="list"
      aria-label={t('dashboards:grid.label')}
      data-testid="cdash-grid"
      data-dragging={drag === null ? undefined : drag.mode}
    >
      {widgets.map((widget) => {
        const title = titleOf(widget);
        const selected = widget.id === selectedId;
        const position = t('dashboards:grid.position', {
          x: widget.x + 1,
          y: widget.y + 1,
          w: widget.w,
          h: widget.h,
        });
        return (
          <section
            key={widget.id}
            role="listitem"
            className={`cdash-widget${selected ? ' cdash-widget--selected' : ''}${
              drag?.id === widget.id ? ' cdash-widget--dragging' : ''
            }`}
            style={{
              gridColumn: `${String(widget.x + 1)} / span ${String(widget.w)}`,
              gridRow: `${String(widget.y + 1)} / span ${String(widget.h)}`,
            }}
            data-testid="cdash-widget"
            data-widget-id={widget.id}
            data-widget-type={widget.type}
            data-rect={`${String(widget.x)},${String(widget.y)},${String(widget.w)},${String(widget.h)}`}
          >
            <header
              className="cdash-widget__head"
              onPointerDown={(event) => {
                startDrag(event, widget, 'move');
              }}
              onPointerMove={moveDrag}
              onPointerUp={endDrag}
              onPointerCancel={endDrag}
              data-testid="cdash-widget-handle"
            >
              {editing ? (
                <button
                  type="button"
                  className="cdash-widget__grip"
                  aria-label={t('dashboards:grid.handle', {
                    type: typeLabel(widget),
                    title,
                    position,
                  })}
                  aria-describedby="cdash-grid-keys"
                  data-testid="cdash-widget-grip"
                  onKeyDown={(event) => {
                    onHandleKeyDown(event, widget);
                  }}
                >
                  <svg width="12" height="12" viewBox="0 0 24 24" aria-hidden="true">
                    <circle cx="8" cy="6" r="1.6" />
                    <circle cx="16" cy="6" r="1.6" />
                    <circle cx="8" cy="12" r="1.6" />
                    <circle cx="16" cy="12" r="1.6" />
                    <circle cx="8" cy="18" r="1.6" />
                    <circle cx="16" cy="18" r="1.6" />
                  </svg>
                </button>
              ) : null}
              <h2 className="cdash-widget__title">
                <SafeText value={title} />
              </h2>
              {editing ? (
                // The widget type is an editing aid; in view mode the title names the widget.
                <span className="cdash-widget__type">{typeLabel(widget)}</span>
              ) : null}
              {editing ? (
                <span className="cdash-widget__tools">
                  <button
                    type="button"
                    className="cdash-icon-button"
                    aria-label={t('dashboards:grid.configure', { title })}
                    aria-pressed={selected}
                    data-testid="cdash-widget-configure"
                    onPointerDown={(event) => {
                      event.stopPropagation();
                    }}
                    onClick={() => {
                      onSelect(widget.id);
                    }}
                  >
                    <svg width="14" height="14" viewBox="0 0 24 24" aria-hidden="true">
                      <path d="M4 20h4L19 9l-4-4L4 16zM14 6l4 4" />
                    </svg>
                  </button>
                  <button
                    type="button"
                    className="cdash-icon-button"
                    aria-label={t('dashboards:grid.remove', { title })}
                    data-testid="cdash-widget-remove"
                    onPointerDown={(event) => {
                      event.stopPropagation();
                    }}
                    onClick={() => {
                      onRemove(widget.id);
                    }}
                  >
                    <svg width="14" height="14" viewBox="0 0 24 24" aria-hidden="true">
                      <path d="M6 6l12 12M18 6L6 18" />
                    </svg>
                  </button>
                </span>
              ) : null}
            </header>
            <div className="cdash-widget__body">{renderBody(widget, bodyHeight(widget.h))}</div>
            {editing ? (
              <span
                className="cdash-widget__resize"
                aria-hidden="true"
                data-testid="cdash-widget-resize"
                onPointerDown={(event) => {
                  startDrag(event, widget, 'resize');
                }}
                onPointerMove={moveDrag}
                onPointerUp={endDrag}
                onPointerCancel={endDrag}
              />
            ) : null}
          </section>
        );
      })}
    </div>
  );
}
