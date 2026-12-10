// SPDX-License-Identifier: Apache-2.0
//
// The properties of what is selected in the map editor (docs/26 §3.3, ADR-0011 C-327): an area
// box's name (1 to 64 characters), colour (six named colours: the name is shown next to the
// swatch, never colour alone) and size; a note's text (1 to 256 characters, new lines allowed);
// the map a sub-map node opens (another saved map). Several selected items show their count and
// the delete. Each field says its limit and what is wrong before the map is saved; typing into a
// field is one undo step per field, not per character. Texts are the operator's own input here,
// drawn on the map as text only (SEC-136).
import { useId, type ReactNode } from 'react';
import { useTranslation } from 'react-i18next';

import { untrusted, type Untrusted } from '../../api/untrusted';
import { SafeText } from '../../components/SafeText';
import { Select } from '../../components/Select';

import {
  AREA_COLORS,
  areaNameProblem,
  COORD_MAX,
  MAX_AREA_NAME,
  MAX_NOTE_TEXT,
  noteTextProblem,
  type AnnotationProblem,
  type AnnotationProblemReason,
  type AreaBox,
  type SubmapNode,
  type TextNote,
} from './model/annotations';
import { parseKey, type EditorDoc } from './model/editor';
import { GRID } from './model/layout';

export interface EditorMapChoice {
  readonly id: string;
  readonly name: Untrusted;
}

export interface TopologyEditorPanelProps {
  readonly doc: EditorDoc;
  readonly selected: ReadonlySet<string>;
  /** Saved maps a sub-map node may open (the map being edited left out). */
  readonly maps: readonly EditorMapChoice[];
  /** Problems found when a save was tried (shown on their fields). */
  readonly problems: readonly AnnotationProblem[];
  /** One change of the document; `typing` names the field being typed into. */
  readonly onChange: (change: (doc: EditorDoc) => EditorDoc, typing?: string) => void;
  readonly onDelete: () => void;
  readonly onClose: () => void;
}

function withArea(doc: EditorDoc, id: string, patch: Partial<AreaBox>): EditorDoc {
  return {
    ...doc,
    annotations: {
      ...doc.annotations,
      areas: doc.annotations.areas.map((a) => (a.id === id ? { ...a, ...patch } : a)),
    },
  };
}

function withNote(doc: EditorDoc, id: string, patch: Partial<TextNote>): EditorDoc {
  return {
    ...doc,
    annotations: {
      ...doc.annotations,
      notes: doc.annotations.notes.map((n) => (n.id === id ? { ...n, ...patch } : n)),
    },
  };
}

function withSubmap(doc: EditorDoc, id: string, patch: Partial<SubmapNode>): EditorDoc {
  return {
    ...doc,
    annotations: {
      ...doc.annotations,
      submaps: doc.annotations.submaps.map((s) => (s.id === id ? { ...s, ...patch } : s)),
    },
  };
}

function sizeOf(value: string): number | null {
  const n = Number(value);
  if (!Number.isFinite(n) || value.trim() === '') return null;
  return Math.min(COORD_MAX, Math.max(GRID, Math.round(n)));
}

export function TopologyEditorPanel(props: TopologyEditorPanelProps) {
  const { t } = useTranslation(['common', 'topology']);
  const keys = [...props.selected];
  const single = keys.length === 1 ? parseKey(keys[0] ?? '') : null;
  const annotationCount = keys.filter((k) => !k.startsWith('node:')).length;
  let body: ReactNode;
  if (single?.kind === 'area') {
    const area = props.doc.annotations.areas.find((a) => a.id === single.id);
    body = area === undefined ? null : <AreaFields area={area} {...props} />;
  } else if (single?.kind === 'note') {
    const note = props.doc.annotations.notes.find((n) => n.id === single.id);
    body = note === undefined ? null : <NoteFields note={note} {...props} />;
  } else if (single?.kind === 'submap') {
    const sub = props.doc.annotations.submaps.find((s) => s.id === single.id);
    body = sub === undefined ? null : <SubmapFields sub={sub} {...props} />;
  } else {
    body = (
      <p data-testid="topo-editor-selection-count">
        {t('topology:topologyEditor.selection.count', { count: keys.length })}
      </p>
    );
  }
  return (
    <aside
      className="topo-card topo-panel topo-editor-panel"
      aria-label={t('topology:topologyEditor.panel.label')}
      data-testid="topo-editor-panel"
      data-kind={single?.kind ?? 'many'}
    >
      <div className="topo-panel__close-row">
        <button
          type="button"
          className="control-button control-button--ghost"
          onClick={props.onClose}
          data-testid="topo-editor-panel-close"
        >
          {t('topology:panel.close')}
        </button>
      </div>
      {body}
      {annotationCount > 0 ? (
        <div className="topo-panel__actions">
          <button
            type="button"
            className="control-button control-button--danger"
            onClick={props.onDelete}
            data-testid="topo-editor-delete"
          >
            {t('topology:topologyEditor.selection.delete', { count: annotationCount })}
          </button>
        </div>
      ) : null}
      <p className="ndm-muted topo-editor-panel__keys">{t('topology:topologyEditor.panel.keys')}</p>
    </aside>
  );
}

function FieldProblem({
  reason,
  max,
  testId,
  id,
}: {
  readonly reason: AnnotationProblemReason | null;
  readonly max: number;
  readonly testId: string;
  readonly id: string;
}) {
  const { t } = useTranslation(['common', 'topology']);
  if (reason === null) return null;
  return (
    <p id={id} className="topo-panel__warn" role="alert" data-testid={testId} data-reason={reason}>
      {t(`topology:topologyEditor.problem.${reason}`, { max })}
    </p>
  );
}

function Count({
  count,
  max,
  testId,
}: {
  readonly count: number;
  readonly max: number;
  readonly testId: string;
}) {
  const { t } = useTranslation(['common', 'topology']);
  return (
    <span
      className={`topo-editor__count${count > max ? ' topo-editor__count--over' : ''}`}
      data-testid={testId}
    >
      {t('topology:topologyEditor.count', { value: count, max })}
    </span>
  );
}

function problemOf(
  problems: readonly AnnotationProblem[],
  key: string,
  field: AnnotationProblem['field'],
): AnnotationProblemReason | null {
  return problems.find((p) => p.key === key && p.field === field)?.reason ?? null;
}

function AreaFields({
  area,
  problems,
  onChange,
}: { readonly area: AreaBox } & TopologyEditorPanelProps) {
  const { t } = useTranslation(['common', 'topology']);
  const id = useId();
  const key = `area:${area.id}`;
  // The operator's own input: shown back as the field's value.
  const name = String(area.name);
  const live = areaNameProblem(name);
  // A required field says so only once the save was tried; the length and control rules at once.
  const reason = live === 'required' ? problemOf(problems, key, 'name') : live;
  return (
    <div className="topo-editor-fields" data-testid="topo-area-fields" data-id={area.id}>
      <h2 className="topo-panel__title">{t('topology:topologyEditor.area.title')}</h2>
      <label className="topo-manual__field" htmlFor={`${id}-name`}>
        <span>{t('topology:topologyEditor.area.name')}</span>
      </label>
      <input
        id={`${id}-name`}
        type="text"
        className="ndm-input"
        value={name}
        aria-invalid={reason !== null}
        aria-describedby={reason === null ? undefined : `${id}-name-problem`}
        onChange={(event) => {
          const value = untrusted(event.target.value);
          onChange((doc) => withArea(doc, area.id, { name: value }), `${key}:name`);
        }}
        data-testid="topo-area-name-input"
      />
      <Count count={name.trim().length} max={MAX_AREA_NAME} testId="topo-area-name-count" />
      <FieldProblem
        id={`${id}-name-problem`}
        reason={reason}
        max={MAX_AREA_NAME}
        testId="topo-area-problem"
      />
      <fieldset className="topo-editor__colors">
        <legend>{t('topology:topologyEditor.area.color')}</legend>
        {AREA_COLORS.map((color) => (
          <label key={color} className="topo-editor__color">
            <input
              type="radio"
              name={`${id}-color`}
              value={color}
              checked={area.color === color}
              onChange={() => {
                onChange((doc) => withArea(doc, area.id, { color }));
              }}
              data-testid="topo-area-color"
            />
            <span className={`topo-editor__swatch topo-area--${color}`} aria-hidden="true" />
            <span>{t(`topology:topologyEditor.color.${color}`)}</span>
          </label>
        ))}
      </fieldset>
      <div className="topo-editor__size">
        <label>
          <span>{t('topology:topologyEditor.area.width')}</span>
          <input
            type="number"
            className="ndm-input"
            min={GRID}
            max={COORD_MAX}
            step={GRID}
            value={area.w}
            onChange={(event) => {
              const w = sizeOf(event.target.value);
              if (w !== null) onChange((doc) => withArea(doc, area.id, { w }), `${key}:w`);
            }}
            data-testid="topo-area-width"
          />
        </label>
        <label>
          <span>{t('topology:topologyEditor.area.height')}</span>
          <input
            type="number"
            className="ndm-input"
            min={GRID}
            max={COORD_MAX}
            step={GRID}
            value={area.h}
            onChange={(event) => {
              const h = sizeOf(event.target.value);
              if (h !== null) onChange((doc) => withArea(doc, area.id, { h }), `${key}:h`);
            }}
            data-testid="topo-area-height"
          />
        </label>
      </div>
    </div>
  );
}

function NoteFields({
  note,
  problems,
  onChange,
}: { readonly note: TextNote } & TopologyEditorPanelProps) {
  const { t } = useTranslation(['common', 'topology']);
  const id = useId();
  const key = `note:${note.id}`;
  const text = String(note.text);
  const live = noteTextProblem(text);
  const reason = live === 'required' ? problemOf(problems, key, 'text') : live;
  return (
    <div className="topo-editor-fields" data-testid="topo-note-fields" data-id={note.id}>
      <h2 className="topo-panel__title">{t('topology:topologyEditor.note.title')}</h2>
      <label className="topo-manual__field" htmlFor={`${id}-text`}>
        <span>{t('topology:topologyEditor.note.text')}</span>
      </label>
      <textarea
        id={`${id}-text`}
        className="ndm-input topo-editor__text"
        rows={5}
        value={text}
        aria-invalid={reason !== null}
        aria-describedby={reason === null ? undefined : `${id}-text-problem`}
        onChange={(event) => {
          const value = untrusted(event.target.value);
          onChange((doc) => withNote(doc, note.id, { text: value }), `${key}:text`);
        }}
        data-testid="topo-note-text-input"
      />
      <Count count={text.trim().length} max={MAX_NOTE_TEXT} testId="topo-note-text-count" />
      <FieldProblem
        id={`${id}-text-problem`}
        reason={reason}
        max={MAX_NOTE_TEXT}
        testId="topo-note-problem"
      />
    </div>
  );
}

function SubmapFields({
  sub,
  maps,
  problems,
  onChange,
}: { readonly sub: SubmapNode } & TopologyEditorPanelProps) {
  const { t } = useTranslation(['common', 'topology']);
  const key = `submap:${sub.id}`;
  const reason = problemOf(problems, key, 'map');
  const known = sub.mapId === '' || maps.some((m) => m.id === sub.mapId);
  return (
    <div className="topo-editor-fields" data-testid="topo-submap-fields" data-id={sub.id}>
      <h2 className="topo-panel__title">{t('topology:topologyEditor.submap.title')}</h2>
      <p className="ndm-muted">{t('topology:topologyEditor.submap.help')}</p>
      <Select<string>
        ariaLabel={t('topology:topologyEditor.submap.map')}
        value={sub.mapId === '' ? null : sub.mapId}
        placeholder={t('topology:topologyEditor.submap.choose')}
        options={[
          ...maps.map((m) => ({
            value: m.id,
            label: <SafeText value={m.name} />,
            search: String(m.name).toLowerCase(),
            'data-testid': `topo-submap-option-${m.id}`,
          })),
          ...(known
            ? []
            : [
                {
                  value: sub.mapId,
                  label: t('topology:topologyEditor.submap.gone'),
                  search: '',
                  'data-testid': `topo-submap-option-${sub.mapId}`,
                },
              ]),
        ]}
        searchable
        width="block"
        onChange={(mapId) => {
          onChange((doc) => withSubmap(doc, sub.id, { mapId }));
        }}
        data-testid="topo-submap-map"
      />
      <FieldProblem
        id={`topo-submap-problem-${sub.id}`}
        reason={reason}
        max={0}
        testId="topo-submap-problem"
      />
    </div>
  );
}
