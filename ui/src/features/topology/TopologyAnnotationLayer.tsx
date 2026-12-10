// SPDX-License-Identifier: Apache-2.0
//
// The annotations of a saved topology map drawn inside the canvas (docs/26 §3.3 and §3.4,
// ADR-0011 C-327): area boxes behind the links (a tinted box with its name; the name says what
// the colour groups, never colour alone), text notes over the links (one text node per line), and
// sub-map nodes beside the devices (a stacked square with the state mark of the map it opens and
// the count of its devices down). Every name and note is typed by an operator and drawn with
// SafeSvgText only (SEC-131, SEC-136). In the editor every annotation is a focusable button the
// canvas binds to its pointer and keyboard handlers; outside it only sub-map nodes are interactive
// (they open their map).
import type { PointerEvent, SVGProps } from 'react';
import { useTranslation } from 'react-i18next';

import type { Untrusted } from '../../api/untrusted';
import { SafeSvgText } from '../../components/SafeSvgText';

import {
  annotationKey,
  MAX_NOTE_TEXT,
  NOTE_LINE_CHARS,
  NOTE_LINE_HEIGHT,
  noteBox,
  noteLines,
  SUBMAP_HALF,
  submapGlyph,
  type AreaBox,
  type SubmapNode,
  type SubmapState,
  type SubmapStatusName,
  type TextNote,
} from './model/annotations';

/**
 * What the canvas binds onto an interactive annotation (role, focus and handlers). Only these
 * props, never a link target: the sub-map node opens its map through its key handler.
 */
export type ItemProps = Pick<
  SVGProps<SVGGElement>,
  | 'role'
  | 'tabIndex'
  | 'aria-pressed'
  | 'onPointerDown'
  | 'onPointerMove'
  | 'onPointerUp'
  | 'onPointerCancel'
  | 'onKeyDown'
>;

/** DOM ids of an annotation's text parts, for aria-labelledby (built outside JSX). */
function partIds(prefix: string, id: string) {
  return {
    areaName: `${prefix}-area-${id}`,
    areaKind: `${prefix}-area-kind-${id}`,
    noteKind: `${prefix}-note-kind-${id}`,
    noteText: `${prefix}-note-${id}`,
    submapName: `${prefix}-submap-${id}`,
    submapState: `${prefix}-submap-state-${id}`,
  };
}

export interface AnnotationLayerProps {
  /** Editor mode: every annotation is selectable, movable and focusable. */
  readonly editing: boolean;
  readonly selected: ReadonlySet<string>;
  /** Interactive props of an item (role, tabIndex, pointer and key handlers). */
  readonly bind: (key: string, target: { readonly mapId?: string }) => ItemProps;
  /** The resize handle of a selected area box (editor only). */
  readonly onResizeDown: (id: string) => (event: PointerEvent<SVGRectElement>) => void;
  /** Prefix of element ids (the canvas test id). */
  readonly idPrefix: string;
}

/** Characters of an area name that fit its width (12 px text). */
function nameChars(width: number): number {
  return Math.max(4, Math.floor((width - 24) / 7.5));
}

export function AreaLayer({
  areas,
  editing,
  selected,
  bind,
  onResizeDown,
  idPrefix,
}: AnnotationLayerProps & { readonly areas: readonly AreaBox[] }) {
  const { t } = useTranslation(['common', 'topology']);
  const single = selected.size === 1;
  return (
    <g className="topo-areas">
      {areas.map((area) => {
        const key = annotationKey('area', area.id);
        const isSelected = selected.has(key);
        const { areaName: nameId, areaKind: kindId } = partIds(idPrefix, area.id);
        return (
          <g
            key={area.id}
            className={`topo-area topo-area--${area.color}${editing ? ' topo-item' : ''}${isSelected ? ' topo-item--selected' : ''}`}
            data-testid="topo-area"
            data-id={area.id}
            data-color={area.color}
            {...(editing
              ? {
                  ...bind(key, {}),
                  'aria-labelledby': `${kindId} ${nameId}`,
                }
              : {})}
          >
            <rect
              className="topo-area__box"
              x={area.x}
              y={area.y}
              width={area.w}
              height={area.h}
              rx={12}
            />
            <SafeSvgText
              id={nameId}
              className="topo-area__name"
              x={area.x + 12}
              y={area.y + 22}
              value={area.name}
              maxChars={nameChars(area.w)}
              data-testid="topo-area-name"
            />
            <text id={kindId} display="none">
              {t('topology:topologyEditor.area.kind', {
                color: t(`topology:topologyEditor.color.${area.color}`),
              })}
            </text>
            {editing && isSelected && single ? (
              <rect
                className="topo-area__handle"
                x={area.x + area.w - 8}
                y={area.y + area.h - 8}
                width={16}
                height={16}
                rx={3}
                onPointerDown={onResizeDown(area.id)}
                data-testid="topo-area-resize"
              />
            ) : null}
          </g>
        );
      })}
    </g>
  );
}

export function NoteLayer({
  notes,
  editing,
  selected,
  bind,
  idPrefix,
}: Omit<AnnotationLayerProps, 'onResizeDown'> & { readonly notes: readonly TextNote[] }) {
  const { t } = useTranslation(['common', 'topology']);
  return (
    <g className="topo-notes">
      {notes.map((note) => {
        const key = annotationKey('note', note.id);
        const isSelected = selected.has(key);
        const box = noteBox(note);
        const lines = noteLines(note.text);
        const { noteKind: kindId, noteText: textId } = partIds(idPrefix, note.id);
        return (
          <g
            key={note.id}
            className={`topo-note${editing ? ' topo-item' : ''}${isSelected ? ' topo-item--selected' : ''}`}
            data-testid="topo-note"
            data-id={note.id}
            {...(editing
              ? { ...bind(key, {}), 'aria-labelledby': `${kindId} ${textId}` }
              : { role: 'note', 'aria-labelledby': textId })}
          >
            <rect
              className="topo-note__box"
              x={note.x}
              y={note.y}
              width={box.width}
              height={box.height}
              rx={6}
            />
            {lines.map((line, index) =>
              String(line) === '' ? null : (
                <SafeSvgText
                  // Lines have no identity of their own: their order is their key.
                  key={index}
                  className="topo-note__line"
                  x={note.x + 8}
                  y={note.y + 8 + 13 + index * NOTE_LINE_HEIGHT}
                  value={line}
                  maxChars={NOTE_LINE_CHARS}
                  aria-hidden="true"
                  data-testid="topo-note-line"
                />
              ),
            )}
            {/* The whole text for assistive technology (one text node, never markup). */}
            <SafeSvgText id={textId} display="none" value={note.text} maxChars={MAX_NOTE_TEXT} />
            <text id={kindId} display="none">
              {t('topology:topologyEditor.note.kind')}
            </text>
          </g>
        );
      })}
    </g>
  );
}

export interface SubmapLayerProps extends Omit<AnnotationLayerProps, 'onResizeDown'> {
  readonly submaps: readonly SubmapNode[];
  readonly states: ReadonlyMap<string, SubmapState>;
  /** Names of the saved maps (a sub-map node added in the editor has no state yet). */
  readonly mapNames: ReadonlyMap<string, Untrusted>;
  /** Outside the editor a sub-map node opens its map. */
  readonly canOpen: boolean;
}

export function SubmapLayer({
  submaps,
  states,
  mapNames,
  editing,
  canOpen,
  selected,
  bind,
  idPrefix,
}: SubmapLayerProps) {
  const { t } = useTranslation(['common', 'topology']);
  const h = SUBMAP_HALF;
  return (
    <g className="topo-submaps">
      {submaps.map((sub) => {
        const key = annotationKey('submap', sub.id);
        const isSelected = selected.has(key);
        const state = states.get(sub.id);
        // A node whose map was chosen in this editing session has no state yet.
        const fromState = state !== undefined && state.mapId === sub.mapId;
        const status: SubmapStatusName = fromState ? state.status : 'unknown';
        const name: Untrusted | null =
          (fromState ? state.name : null) ?? mapNames.get(sub.mapId) ?? null;
        const down = fromState ? state.down : 0;
        const warning = fromState ? state.warning : 0;
        const devices = fromState ? state.devices : null;
        const { submapName: nameId, submapState: stateId } = partIds(idPrefix, sub.id);
        const interactive = editing || (canOpen && sub.mapId !== '' && status !== 'deleted');
        const describe =
          devices === null
            ? t('topology:topologyEditor.submap.describeNew')
            : t('topology:topologyEditor.submap.describe', {
                state: t(`topology:topologyEditor.submap.state.${status}`),
                devices,
                down,
                warning,
              });
        return (
          <g
            key={sub.id}
            className={`topo-submap topo-submap--${status}${interactive ? ' topo-item' : ''}${isSelected ? ' topo-item--selected' : ''}`}
            transform={`translate(${String(sub.x)} ${String(sub.y)})`}
            data-testid="topo-submap"
            data-id={sub.id}
            data-map-id={sub.mapId}
            data-status={status}
            {...(interactive
              ? { ...bind(key, { mapId: sub.mapId }), 'aria-labelledby': `${nameId} ${stateId}` }
              : {})}
          >
            {isSelected ? (
              <rect
                className="topo-node__ring"
                x={-h - 7}
                y={-h - 7}
                width={2 * h + 14}
                height={2 * h + 14}
                rx={10}
              />
            ) : null}
            <rect
              className="topo-submap__back"
              x={-h + 5}
              y={-h - 5}
              width={2 * h}
              height={2 * h}
              rx={6}
            />
            <rect
              className="topo-submap__shape"
              x={-h}
              y={-h}
              width={2 * h}
              height={2 * h}
              rx={6}
            />
            <text className="topo-submap__glyph" textAnchor="middle" dominantBaseline="central">
              {submapGlyph(status)}
            </text>
            {down > 0 || warning > 0 ? (
              <g
                className={`topo-submap__count topo-submap__count--${down > 0 ? 'down' : 'warning'}`}
                transform={`translate(${String(h)} ${String(-h)})`}
                data-testid="topo-submap-count"
              >
                <circle r={9} />
                <text textAnchor="middle" dominantBaseline="central">
                  {String(Math.min(99, down > 0 ? down : warning))}
                </text>
              </g>
            ) : null}
            <SafeSvgText
              id={nameId}
              className="topo-node__label"
              y={h + 16}
              textAnchor="middle"
              value={
                name ??
                (status === 'deleted' ? t('topology:topologyEditor.submap.deletedName') : null)
              }
              maxChars={22}
              data-testid="topo-submap-name"
            />
            <text id={stateId} display="none">
              {describe}
            </text>
          </g>
        );
      })}
    </g>
  );
}
