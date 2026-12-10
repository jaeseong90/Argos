// SPDX-License-Identifier: Apache-2.0
//
// The properties panel of the floor plan editor (docs/26 4.4, ADR-0011 C-328): with nothing
// selected, the room's name, grid and notes; with racks selected, their name (one rack), facing,
// U height, numbering, notes, place and size (one object); with structures, their kind, label,
// place and size; several objects of a kind are edited together (bulk edit, "mixed" where they
// differ); racks and structures together can only be turned, copied or removed. The refusals of
// the last save or check for the selected objects are listed under their fields. The rack row
// tool's settings show here while that tool is chosen.
import type { TFunction } from 'i18next';
import { useTranslation } from 'react-i18next';

import { untrusted, type Untrusted } from '../../api/untrusted';
import { SafeText } from '../../components/SafeText';

import { ChoiceField, CommitField, shared } from './EditorFields';
import { fieldText, reasonText, structureName } from './editorText';
import { textOf } from './formValues';
import type { FieldRefusal } from './model/batch';
import type { DraftItem, DraftRack, DraftRoomFields, DraftStructure } from './model/draft';
import {
  FACINGS,
  RACK_CELLS_MAX,
  ROOM_COLS_MAX,
  ROOM_COLS_MIN,
  ROOM_ROWS_MAX,
  ROOM_ROWS_MIN,
  STRUCTURE_KINDS,
  type Facing,
  type StructureKind,
} from './model/floor';
import { RACK_NAME_MAX } from './model/naming';
import { NUMBERINGS, U_HEIGHT_MAX, U_HEIGHT_MIN, type Numbering } from './model/rack';
import { ROW_COUNT_MAX, type RowSpec } from './model/rowTool';

export interface RackChange {
  readonly name?: Untrusted;
  readonly facing?: Facing;
  readonly uHeight?: number;
  readonly numbering?: Numbering;
  readonly notes?: Untrusted;
  readonly x?: number;
  readonly y?: number;
  readonly w?: number;
  readonly h?: number;
}

export interface StructureChange {
  readonly structure?: StructureKind;
  readonly label?: Untrusted;
  readonly x?: number;
  readonly y?: number;
  readonly w?: number;
  readonly h?: number;
}

export interface EditorPanelProps {
  readonly room: DraftRoomFields;
  readonly selected: readonly DraftItem[];
  readonly refusals: ReadonlyMap<string, readonly FieldRefusal[]>;
  readonly roomRefusals: readonly FieldRefusal[];
  readonly onRoom: (fields: Partial<DraftRoomFields>) => void;
  readonly onRacks: (fields: RackChange) => void;
  readonly onStructures: (fields: StructureChange) => void;
  readonly onRotate: () => void;
  readonly onDuplicate: () => void;
  readonly onDelete: () => void;
  readonly onExtendRow: () => void;
  readonly onDeleteRoom: () => void;
  readonly canDeleteRoom: boolean;
}

function intOf(text: string): number {
  return Number.parseInt(text, 10);
}

/** The first refusal of a field among the selected objects, in words. */
function errorOf(
  t: TFunction<['common', 'topology']>,
  items: readonly DraftItem[],
  refusals: ReadonlyMap<string, readonly FieldRefusal[]>,
  fields: readonly string[],
): string | null {
  for (const item of items) {
    const found = refusals.get(item.key)?.find((r) => fields.includes(r.field));
    if (found !== undefined) return reasonText(t, found.reason);
  }
  return null;
}

export function EditorPanel(props: EditorPanelProps) {
  const { t } = useTranslation(['common', 'topology']);
  const { selected, refusals } = props;
  const racks = selected.filter((i): i is DraftRack => i.kind === 'rack');
  const structures = selected.filter((i): i is DraftStructure => i.kind === 'structure');
  const one = selected.length === 1 ? selected[0] : undefined;
  const facingOptions = FACINGS.map((f) => ({
    value: f,
    label: t(`topology:facility.form.facings.${f}`),
  }));
  const err = (fields: readonly string[]) => errorOf(t, selected, refusals, fields);

  const actions = (
    <div className="facility-props__actions">
      <button
        type="button"
        className="control-button"
        onClick={props.onRotate}
        data-testid="facility-props-rotate"
      >
        {t('topology:facilityEditor.action.rotate')}
      </button>
      <button
        type="button"
        className="control-button"
        onClick={props.onDuplicate}
        data-testid="facility-props-duplicate"
      >
        {t('topology:facilityEditor.action.duplicate')}
      </button>
      {racks.length > 0 && structures.length === 0 ? (
        <button
          type="button"
          className="control-button"
          onClick={props.onExtendRow}
          data-testid="facility-props-extend"
        >
          {t('topology:facilityEditor.action.extendRow')}
        </button>
      ) : null}
      <button
        type="button"
        className="control-button control-button--danger"
        onClick={props.onDelete}
        data-testid="facility-props-delete"
      >
        {t('topology:facilityEditor.action.delete')}
      </button>
    </div>
  );

  const placeFields = (
    item: DraftItem,
    maxW: number,
    maxH: number,
    onChange: (f: { x?: number; y?: number; w?: number; h?: number }) => void,
  ) => (
    <div className="facility-props__grid">
      <CommitField
        label={t('topology:facilityEditor.field.x')}
        kind="number"
        min={0}
        max={props.room.cols - 1}
        value={String(item.x)}
        onCommit={(v) => {
          onChange({ x: intOf(v) });
        }}
        error={err(['x'])}
        data-testid="facility-prop-x"
      />
      <CommitField
        label={t('topology:facilityEditor.field.y')}
        kind="number"
        min={0}
        max={props.room.rows - 1}
        value={String(item.y)}
        onCommit={(v) => {
          onChange({ y: intOf(v) });
        }}
        error={err(['y'])}
        data-testid="facility-prop-y"
      />
      <CommitField
        label={t('topology:facilityEditor.field.w')}
        kind="number"
        min={1}
        max={maxW}
        value={String(item.w)}
        onCommit={(v) => {
          onChange({ w: intOf(v) });
        }}
        error={err(['w'])}
        data-testid="facility-prop-w"
      />
      <CommitField
        label={t('topology:facilityEditor.field.h')}
        kind="number"
        min={1}
        max={maxH}
        value={String(item.h)}
        onCommit={(v) => {
          onChange({ h: intOf(v) });
        }}
        error={err(['h'])}
        data-testid="facility-prop-h"
      />
    </div>
  );

  if (selected.length === 0) {
    const roomErr = (field: string) => {
      const found = props.roomRefusals.find((r) => r.field === field);
      return found === undefined ? null : reasonText(t, found.reason);
    };
    // Operator text into an input's value (a DOM property, never markup).
    const roomName = textOf(props.room.name);
    const roomNotes = textOf(props.room.notes);
    return (
      <div className="facility-props" data-testid="facility-props" data-kind="room">
        <h3 className="facility-props__title">{t('topology:facilityEditor.props.room')}</h3>
        <CommitField
          label={t('topology:facilityEditor.field.name')}
          value={roomName}
          maxChars={64}
          onCommit={(v) => {
            props.onRoom({ name: untrusted(v.trim()) });
          }}
          error={roomErr('name')}
          data-testid="facility-prop-room-name"
        />
        <div className="facility-props__grid">
          <CommitField
            label={t('topology:facilityEditor.field.grid_cols')}
            kind="number"
            min={ROOM_COLS_MIN}
            max={ROOM_COLS_MAX}
            value={String(props.room.cols)}
            onCommit={(v) => {
              props.onRoom({ cols: intOf(v) });
            }}
            error={roomErr('grid_cols')}
            data-testid="facility-prop-cols"
          />
          <CommitField
            label={t('topology:facilityEditor.field.grid_rows')}
            kind="number"
            min={ROOM_ROWS_MIN}
            max={ROOM_ROWS_MAX}
            value={String(props.room.rows)}
            onCommit={(v) => {
              props.onRoom({ rows: intOf(v) });
            }}
            error={roomErr('grid_rows')}
            data-testid="facility-prop-rows"
          />
        </div>
        <CommitField
          label={t('topology:facilityEditor.field.notes')}
          kind="textarea"
          maxChars={256}
          value={roomNotes}
          onCommit={(v) => {
            props.onRoom({ notes: untrusted(v) });
          }}
          error={roomErr('notes')}
          data-testid="facility-prop-room-notes"
        />
        <p className="ndm-muted facility-props__hint">
          {t('topology:facilityEditor.props.nothingSelected')}
        </p>
        {props.canDeleteRoom ? (
          <button
            type="button"
            className="control-button control-button--danger"
            onClick={props.onDeleteRoom}
            data-testid="facility-room-delete"
          >
            {t('topology:facilityEditor.action.deleteRoom')}
          </button>
        ) : null}
      </div>
    );
  }

  if (racks.length > 0 && structures.length > 0) {
    return (
      <div className="facility-props" data-testid="facility-props" data-kind="mixed">
        <h3 className="facility-props__title">
          {t('topology:facilityEditor.props.objects', { count: selected.length })}
        </h3>
        <p className="ndm-muted">{t('topology:facilityEditor.props.mixedKinds')}</p>
        {actions}
        <Refusals items={selected} refusals={refusals} />
      </div>
    );
  }

  if (racks.length > 0) {
    const rackName = textOf(racks[0]?.name);
    return (
      <div className="facility-props" data-testid="facility-props" data-kind="rack">
        <h3 className="facility-props__title">
          {one === undefined ? (
            t('topology:facilityEditor.props.racks', { count: racks.length })
          ) : (
            <SafeText value={racks[0]?.name ?? ''} />
          )}
        </h3>
        {one !== undefined ? (
          <CommitField
            label={t('topology:facilityEditor.field.name')}
            value={rackName}
            maxChars={RACK_NAME_MAX}
            onCommit={(v) => {
              props.onRacks({ name: untrusted(v.trim()) });
            }}
            error={err(['name'])}
            data-testid="facility-prop-name"
          />
        ) : null}
        <ChoiceField
          label={t('topology:facilityEditor.field.facing')}
          value={shared(racks, (r) => r.facing)}
          options={facingOptions}
          onCommit={(facing) => {
            props.onRacks({ facing });
          }}
          data-testid="facility-prop-facing"
        />
        <div className="facility-props__grid">
          <CommitField
            label={t('topology:facilityEditor.field.u_height')}
            kind="number"
            min={U_HEIGHT_MIN}
            max={U_HEIGHT_MAX}
            value={(() => {
              const v = shared(racks, (r) => r.uHeight);
              return v === null ? null : String(v);
            })()}
            onCommit={(v) => {
              props.onRacks({ uHeight: intOf(v) });
            }}
            error={err(['u_height'])}
            data-testid="facility-prop-uheight"
          />
          <ChoiceField
            label={t('topology:facilityEditor.field.numbering')}
            value={shared(racks, (r) => r.numbering)}
            options={NUMBERINGS.map((n) => ({
              value: n,
              label: t(`topology:facility.form.numberings.${n}`),
            }))}
            onCommit={(numbering) => {
              props.onRacks({ numbering });
            }}
            data-testid="facility-prop-numbering"
          />
        </div>
        <CommitField
          label={t('topology:facilityEditor.field.notes')}
          kind="textarea"
          maxChars={256}
          value={shared(racks, (r) => String(r.notes))}
          onCommit={(v) => {
            props.onRacks({ notes: untrusted(v) });
          }}
          error={err(['notes'])}
          data-testid="facility-prop-notes"
        />
        {one === undefined
          ? null
          : placeFields(one, RACK_CELLS_MAX, RACK_CELLS_MAX, (f) => {
              props.onRacks(f);
            })}
        {actions}
        <Refusals items={selected} refusals={refusals} />
      </div>
    );
  }

  const structureTitle =
    one === undefined
      ? t('topology:facilityEditor.props.structures', { count: structures.length })
      : structureName(t, structures[0]?.structure ?? 'other');
  return (
    <div className="facility-props" data-testid="facility-props" data-kind="structure">
      <h3 className="facility-props__title">{structureTitle}</h3>
      <ChoiceField
        label={t('topology:facilityEditor.field.kind')}
        value={shared(structures, (s) => s.structure)}
        options={STRUCTURE_KINDS.map((k) => ({ value: k, label: structureName(t, k) }))}
        onCommit={(structure) => {
          props.onStructures({ structure });
        }}
        data-testid="facility-prop-kind"
      />
      <CommitField
        label={t('topology:facilityEditor.field.label')}
        value={shared(structures, (s) => String(s.label))}
        maxChars={32}
        onCommit={(v) => {
          props.onStructures({ label: untrusted(v.trim()) });
        }}
        error={err(['label'])}
        data-testid="facility-prop-label"
      />
      {one === undefined
        ? null
        : placeFields(one, ROOM_COLS_MAX, ROOM_ROWS_MAX, (f) => {
            props.onStructures(f);
          })}
      {actions}
      <Refusals items={selected} refusals={refusals} />
    </div>
  );
}

function Refusals({
  items,
  refusals,
}: {
  readonly items: readonly DraftItem[];
  readonly refusals: ReadonlyMap<string, readonly FieldRefusal[]>;
}) {
  const { t } = useTranslation(['common', 'topology']);
  const rows = items.flatMap((item) =>
    (refusals.get(item.key) ?? []).map((r, i) => ({ item, r, key: `${item.key}-${String(i)}` })),
  );
  if (rows.length === 0) return null;
  return (
    <ul className="facility-props__refusals" data-testid="facility-props-refusals">
      {rows.map(({ item, r, key }) => (
        <li key={key}>
          <span aria-hidden="true">! </span>
          {item.kind === 'rack' ? <SafeText value={item.name} /> : structureName(t, item.structure)}
          {` (${fieldText(t, r.field)}): `}
          {reasonText(t, r.reason)}
        </li>
      ))}
    </ul>
  );
}

export interface RowToolPanelProps {
  readonly spec: RowSpec;
  readonly onChange: (spec: RowSpec) => void;
  /** How many racks of the preview fit. */
  readonly fit: number;
  readonly onAdd: () => void;
}

/** The rack row tool's settings (the plan shows the row; a click or drag there sets its start). */
export function RowToolPanel({ spec, onChange, fit, onAdd }: RowToolPanelProps) {
  const { t } = useTranslation(['common', 'topology']);
  const set = (fields: Partial<RowSpec>) => {
    onChange({ ...spec, ...fields });
  };
  const num = (
    key: 'digits' | 'start' | 'count' | 'x' | 'y' | 'uHeight',
    min: number,
    max: number,
  ) => (
    <CommitField
      label={t(`topology:facilityEditor.row.${key}`)}
      kind="number"
      min={min}
      max={max}
      value={String(spec[key])}
      onCommit={(v) => {
        const n = intOf(v);
        set({ [key]: Math.max(min, Math.min(max, n)) });
      }}
      data-testid={`facility-row-${key}`}
    />
  );
  return (
    <div className="facility-props" data-testid="facility-row-tool">
      <h3 className="facility-props__title">{t('topology:facilityEditor.row.title')}</h3>
      <p className="ndm-muted facility-props__hint">{t('topology:facilityEditor.row.hint')}</p>
      <div className="facility-props__grid">
        <CommitField
          label={t('topology:facilityEditor.row.prefix')}
          value={spec.prefix}
          maxChars={16}
          onCommit={(v) => {
            set({ prefix: v.trim() });
          }}
          data-testid="facility-row-prefix"
        />
        <CommitField
          label={t('topology:facilityEditor.row.row')}
          value={spec.row}
          maxChars={8}
          onCommit={(v) => {
            set({ row: v.trim() });
          }}
          data-testid="facility-row-row"
        />
        {num('digits', 1, 4)}
        {num('start', 0, 9999)}
        {num('count', 1, ROW_COUNT_MAX)}
        {num('uHeight', U_HEIGHT_MIN, U_HEIGHT_MAX)}
        {num('x', 0, ROOM_COLS_MAX - 1)}
        {num('y', 0, ROOM_ROWS_MAX - 1)}
      </div>
      <ChoiceField
        label={t('topology:facilityEditor.row.direction')}
        value={spec.direction}
        options={[
          { value: 'horizontal', label: t('topology:facilityEditor.row.horizontal') },
          { value: 'vertical', label: t('topology:facilityEditor.row.vertical') },
        ]}
        onCommit={(direction) => {
          set({ direction });
        }}
        data-testid="facility-row-direction"
      />
      <div className="facility-props__grid">
        <ChoiceField
          label={t('topology:facilityEditor.row.facing')}
          value={spec.facing}
          options={FACINGS.map((f) => ({
            value: f,
            label: t(`topology:facility.form.facings.${f}`),
          }))}
          onCommit={(facing) => {
            set({ facing });
          }}
          data-testid="facility-row-facing"
        />
        <ChoiceField
          label={t('topology:facilityEditor.row.depth')}
          value={String(spec.depth) as '1' | '2'}
          options={[
            { value: '1', label: t('topology:facilityEditor.row.depthCells', { count: 1 }) },
            { value: '2', label: t('topology:facilityEditor.row.depthCells', { count: 2 }) },
          ]}
          onCommit={(depth) => {
            set({ depth: depth === '2' ? 2 : 1 });
          }}
          data-testid="facility-row-depth"
        />
      </div>
      <p role="status" className="facility-props__hint" data-testid="facility-row-fit">
        {t('topology:facilityEditor.row.fit', { fit, count: spec.count })}
      </p>
      <button
        type="button"
        className="control-button control-button--primary"
        disabled={fit !== spec.count || spec.count === 0}
        onClick={onAdd}
        data-testid="facility-row-add"
      >
        {t('topology:facilityEditor.row.add', { count: spec.count })}
      </button>
    </div>
  );
}
