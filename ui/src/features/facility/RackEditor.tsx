// SPDX-License-Identifier: Apache-2.0
//
// The rack edit session (docs/26 4.2, 4.6, ADR-0011 C-328): the rack's mounted items change in a
// draft, never on the server: built-in generic device types (server 1, 2, 4 U, switch 1, 2 U,
// patch panel, blank, horizontal PDU, storage 2, 4 U; full depth), unplaced monitored equipment
// dragged onto a unit or placed from the keyboard, equipment found by search (the mount dialog),
// items moved by units (drag or arrow keys), resized, relabelled, turned to another face (R) and
// removed (Delete), undo and redo (Ctrl+Z, Ctrl+Y). One Save sends every change as one batch
// (`POST /facility/racks/{rackId}/batch`, at most 200 operations: a larger draft is refused, never
// split). A save refused because someone changed the rack meanwhile offers to reapply the changes
// on top or to discard them. The rack's own settings and deletion stay immediate (their dialog).
// Leaving with unsaved changes asks in the screen.
import {
  useCallback,
  useEffect,
  useMemo,
  useRef,
  useState,
  type KeyboardEvent,
  type ReactNode,
  type RefObject,
} from 'react';
import { useTranslation } from 'react-i18next';
import { useBlocker } from 'react-router';

import { isApiError } from '../../api/errors';
import {
  batchFacilityRack,
  getFacilityRack,
  type FacilityRack,
  type FacilityUnplacedEntity,
} from '../../api/facility';
import { untrusted } from '../../api/untrusted';
import { Notice } from '../../components/Notice';

import { LeaveDialog } from './EditorDialogs';
import { fieldText, reasonText } from './editorText';
import { FacilityForm, type EntityChoice, type FormValues } from './FacilityForm';
import { ItemPanel } from './FacilityParts';
import { entityChoiceOf, itemValues } from './formValues';
import { mapErrors, RACK_BATCH_MAX_OPS, type MappedErrors } from './model/batch';
import { DEVICE_TYPES, deviceType, ENTITY_ITEM_KIND } from './model/deviceTypes';
import type { FigureLabels } from './model/figures';
import { healthOf } from './model/floor';
import {
  canRedo,
  canUndo,
  commit,
  historyKey,
  redo,
  startHistory,
  undo,
  type History,
} from './model/history';
import {
  freeStarts,
  ITEM_KINDS,
  ITEM_U_MAX,
  startAtRow,
  type Face,
  type MountProblem,
  type Rack,
  type RackEntity,
  type RackItem,
  type Side,
} from './model/rack';
import {
  addRackItem,
  changeRackItem,
  isNewItem,
  mountProblems,
  nextFace,
  rackBatch,
  rackDraftOf,
  rebaseRack,
  removeRackItem,
  type RackDraft,
  type RackEdit,
} from './model/rackDraft';
import { toRack } from './model/wire';
import { RackElevation, type RackFaces } from './RackElevation';
import { FACILITY_DRAG_TYPE, UnplacedPanel } from './UnplacedPanel';

export interface RackEditorProps {
  readonly rack: FacilityRack;
  readonly faces: RackFaces;
  /** The selected saved item (the address's `item`); a new item's selection stays in the session. */
  readonly selectedId: string | null;
  readonly onSelect: (itemId: string | null) => void;
  readonly onClose: () => void;
  readonly onSaved: () => Promise<void>;
  readonly figureLabels: FigureLabels;
  /** The mount dialog's equipment search. */
  readonly search: (q: string) => Promise<EntityChoice[]>;
  /** The rack settings button (its dialog stays immediate). */
  readonly settings: ReactNode;
}

interface Session {
  readonly base: readonly RackItem[];
  readonly version: number;
  readonly history: History<RackDraft>;
}

function startSession(rack: FacilityRack): Session {
  const items = toRack(rack).items;
  return { base: items, version: rack.version, history: startHistory(rackDraftOf(items)) };
}

function isTextField(target: EventTarget | null): boolean {
  const el = target as HTMLElement | null;
  if (el === null || typeof el.tagName !== 'string') return false;
  const tag = el.tagName.toLowerCase();
  return tag === 'input' || tag === 'textarea' || tag === 'select' || el.isContentEditable;
}

function entityOf(entity: FacilityUnplacedEntity['entity'], status: string | null): RackEntity {
  return {
    id: entity.id,
    kind: entity.kind,
    name: entity.name,
    health: healthOf(status),
    figures: [],
  };
}

type NoticeState = {
  readonly tone: 'info' | 'warn' | 'error' | 'success';
  readonly text: string;
  readonly id: string;
};

export function RackEditor({
  rack,
  faces,
  selectedId: addressSelected,
  onSelect: onAddressSelect,
  onClose,
  onSaved,
  figureLabels,
  search,
  settings,
}: RackEditorProps) {
  const { t } = useTranslation(['common', 'topology']);
  const model: Rack = useMemo(() => toRack(rack).rack, [rack]);
  const [session, setSession] = useState<Session>(() => startSession(rack));
  const [server, setServer] = useState<MappedErrors | null>(null);
  const [notice, setNotice] = useState<NoticeState | null>(null);
  const [busy, setBusy] = useState(false);
  const [dialog, setDialog] = useState<'mount' | 'item' | 'leave' | null>(null);
  const [conflict, setConflict] = useState<{ items: RackItem[]; version: number } | null>(null);
  const leaving = useRef<'close' | null>(null);
  const skipGuard = useRef(false);
  const chosen = useRef(new Map<string, EntityChoice>());

  const draft = session.history.present;
  const plan = useMemo(() => rackBatch(session.base, draft), [session, draft]);
  const dirty = plan.ops.length > 0;
  const problems = useMemo(() => mountProblems(model, draft), [model, draft]);
  // A new item has no id the address can hold (`item` is a UUID): its selection is kept here.
  const [newSelected, setNewSelected] = useState<string | null>(null);
  const selectedId = newSelected ?? addressSelected;
  const onSelect = (id: string | null): void => {
    if (id !== null && isNewItem(id)) {
      setNewSelected(id);
      onAddressSelect(null);
    } else {
      setNewSelected(null);
      onAddressSelect(id);
    }
  };
  const selected = draft.items.find((i) => i.id === selectedId) ?? null;
  const placed = useMemo(
    () => new Set(draft.items.flatMap((i) => (i.entity === null ? [] : [i.entity.id]))),
    [draft],
  );

  const blocker = useBlocker(
    ({ currentLocation, nextLocation }) =>
      dirty && !skipGuard.current && currentLocation.pathname !== nextLocation.pathname,
  );
  // A blocked navigation opens the leave dialog (derived from the blocker, not copied to state).
  useEffect(() => {
    if (!dirty) return undefined;
    const onBeforeUnload = (event: BeforeUnloadEvent): void => {
      event.preventDefault();
    };
    window.addEventListener('beforeunload', onBeforeUnload);
    return () => {
      window.removeEventListener('beforeunload', onBeforeUnload);
    };
  }, [dirty]);

  const say = (tone: NoticeState['tone'], text: string, id = 'facility-notice'): void => {
    setNotice({ tone, text, id });
  };
  const refusalText = (problem: MountProblem | 'hidden'): string =>
    t('topology:facilityEditor.refused.mount', { reason: reasonText(t, problem) });

  const apply = (result: RackEdit, select = true): boolean => {
    if (!result.ok) {
      say('warn', refusalText(result.problem), 'facility-refused');
      return false;
    }
    setSession((s) => ({ ...s, history: commit(s.history, result.draft) }));
    if (select) onSelect(result.id);
    setNotice(null);
    return true;
  };

  const addDevice = (typeId: string, uStart: number | null, face: Face | null = null): void => {
    const type = deviceType(typeId);
    if (type === undefined) return;
    const f = face ?? type.face;
    const start = uStart ?? freeStarts(model, draft.items, f, type.uSize)[0] ?? null;
    if (start === null) {
      say('warn', t('topology:facilityEditor.refused.rackFull'), 'facility-refused');
      return;
    }
    apply(
      addRackItem(draft, model, {
        uStart: start,
        uSize: type.uSize,
        face: f,
        kind: type.kind,
        label: untrusted(t(`topology:facilityEditor.device.${type.id}`)),
        entity: null,
        notes: null,
      }),
    );
  };

  const placeEntity = (
    entry: FacilityUnplacedEntity,
    uStart: number,
    uSize: number,
    face: Face,
  ): void => {
    apply(
      addRackItem(draft, model, {
        uStart,
        uSize,
        face,
        kind: ENTITY_ITEM_KIND,
        label: null,
        entity: entityOf(entry.entity, entry.status),
        notes: null,
      }),
    );
  };

  // The unplaced entries the panel last showed, for drops (the payload carries the id only).
  const unplacedSeen = useRef(new Map<string, FacilityUnplacedEntity>());

  const onDropAt = (row: number, side: Side, transfer: DataTransfer): void => {
    let payload: { type?: unknown; id?: unknown } = {};
    try {
      payload = JSON.parse(transfer.getData(FACILITY_DRAG_TYPE)) as typeof payload;
    } catch {
      return;
    }
    if (typeof payload.id !== 'string') return;
    if (payload.type === 'device') {
      const type = deviceType(payload.id);
      if (type === undefined) return;
      addDevice(type.id, startAtRow(row, type.uSize, model.uHeight, model.numbering));
      return;
    }
    if (payload.type === 'entity') {
      const entry = unplacedSeen.current.get(payload.id);
      if (entry === undefined) return;
      placeEntity(entry, startAtRow(row, 1, model.uHeight, model.numbering), 1, side);
    }
  };

  const remove = (id: string): void => {
    const next = removeRackItem(draft, id);
    if (next === draft) return;
    setSession((s) => ({ ...s, history: commit(s.history, next) }));
    onSelect(null);
  };

  const onKeyDown = (event: KeyboardEvent<HTMLDivElement>): void => {
    if (isTextField(event.target) || dialog !== null) return;
    const history = historyKey(event);
    if (history !== null) {
      event.preventDefault();
      setSession((s) => ({
        ...s,
        history: history === 'undo' ? undo(s.history) : redo(s.history),
      }));
      return;
    }
    if (selected === null || event.ctrlKey || event.metaKey || event.altKey) return;
    if (event.key === 'Delete' || event.key === 'Backspace') {
      event.preventDefault();
      remove(selected.id);
    } else if (event.key === 'r' || event.key === 'R') {
      event.preventDefault();
      apply(changeRackItem(draft, model, selected.id, { face: nextFace(selected.face) }));
    }
  };

  const finishLeaving = (): void => {
    const closing = leaving.current === 'close';
    leaving.current = null;
    setDialog(null);
    if (blocker.state === 'blocked') blocker.proceed();
    else if (closing) onClose();
  };

  const save = async (dryRun: boolean): Promise<boolean> => {
    if (plan.ops.length === 0) {
      say('info', t('topology:facilityEditor.save.nothing'), 'facility-saved');
      return true;
    }
    if (problems.size > 0) {
      say(
        'error',
        t('topology:facilityEditor.save.mount', { count: problems.size }),
        'facility-save-problem',
      );
      return false;
    }
    if (plan.ops.length > RACK_BATCH_MAX_OPS) {
      say(
        'error',
        t('topology:facilityEditor.save.tooMany', {
          count: plan.ops.length,
          max: RACK_BATCH_MAX_OPS,
        }),
        'facility-save-problem',
      );
      return false;
    }
    setBusy(true);
    try {
      const result = (
        await batchFacilityRack(rack.id, { ops: plan.ops, ...(dryRun ? { dry_run: true } : {}) })
      ).data;
      setServer(null);
      const counts = {
        created: result.counts.created,
        updated: result.counts.updated,
        deleted: result.counts.deleted,
      };
      if (dryRun || result.rack === null) {
        say('success', t('topology:facilityEditor.save.checked', counts), 'facility-checked');
        return true;
      }
      const ids = new Map(result.created.map((c) => [c.ref ?? '', c.id]));
      setSession(startSession(result.rack));
      if (selectedId !== null) onSelect(ids.get(selectedId) ?? selectedId);
      say('success', t('topology:facilityEditor.save.saved', counts), 'facility-saved');
      await onSaved();
      return true;
    } catch (error) {
      if (isApiError(error) && error.status === 409 && error.code === 'version_conflict') {
        try {
          const current = (await getFacilityRack(rack.id)).data;
          setConflict({ items: toRack(current).items, version: current.version });
          say('error', t('topology:facilityEditor.conflict.rackNotice'), 'facility-conflict');
        } catch {
          say('error', t('topology:facilityEditor.save.failed'), 'facility-save-problem');
        }
        return false;
      }
      if (
        isApiError(error) &&
        error.details.length > 0 &&
        (error.status === 400 || error.status === 409)
      ) {
        const mapped = mapErrors(error.details, plan.opKeys);
        setServer(mapped);
        say(
          'error',
          t('topology:facilityEditor.save.refused', { count: mapped.byKey.size }),
          'facility-save-problem',
        );
        return false;
      }
      say('error', t('topology:facilityEditor.save.failed'), 'facility-save-problem');
      return false;
    } finally {
      setBusy(false);
    }
  };

  const reapply = (): void => {
    if (conflict === null) return;
    const merged = rebaseRack(session.base, draft, conflict.items);
    setSession({
      base: conflict.items,
      version: conflict.version,
      history: startHistory(merged.draft),
    });
    setConflict(null);
    setServer(null);
    const after = mountProblems(model, merged.draft);
    say(
      after.size > 0 || merged.dropped.length > 0 ? 'warn' : 'info',
      [
        t('topology:facilityEditor.conflict.reapplied'),
        merged.dropped.length > 0
          ? t('topology:facilityEditor.conflict.dropped', { count: merged.dropped.length })
          : '',
        after.size > 0 ? t('topology:facilityEditor.save.mount', { count: after.size }) : '',
      ]
        .filter((s) => s !== '')
        .join(' '),
      'facility-conflict-reapplied',
    );
  };

  const discardMine = (): void => {
    if (conflict === null) return;
    setSession({
      base: conflict.items,
      version: conflict.version,
      history: startHistory(rackDraftOf(conflict.items)),
    });
    setConflict(null);
    setServer(null);
    say('info', t('topology:facilityEditor.conflict.discarded'), 'facility-conflict-discarded');
    void onSaved();
  };

  const done = (): void => {
    if (!dirty) {
      onClose();
      return;
    }
    leaving.current = 'close';
    setDialog('leave');
  };

  // Entities found by the form's search, so a chosen one can be shown before the rack reloads.
  const searchEntities = useCallback(
    async (q: string) => {
      const found = await search(q);
      for (const f of found) chosen.current.set(f.id, f);
      return found;
    },
    [search],
  );
  const itemFields = (forEntity: boolean) => [
    {
      key: 'kind',
      kind: 'select' as const,
      label: t('topology:facility.form.kind'),
      options: ITEM_KINDS.map((k) => ({ value: k, label: t(`topology:rack.kind.${k}`) })),
    },
    ...(forEntity
      ? [
          {
            key: 'entity_id',
            kind: 'entity' as const,
            label: t('topology:facility.form.entity'),
            search: searchEntities,
          },
        ]
      : []),
    { key: 'label', kind: 'text' as const, label: t('topology:facility.form.label'), maxChars: 64 },
    {
      key: 'u_start',
      kind: 'int' as const,
      label: t('topology:facility.form.uStart'),
      min: 1,
      max: model.uHeight,
    },
    {
      key: 'u_size',
      kind: 'int' as const,
      label: t('topology:facility.form.uSize'),
      min: 1,
      max: ITEM_U_MAX,
    },
    {
      key: 'face',
      kind: 'select' as const,
      label: t('topology:facility.form.face'),
      options: (['front', 'rear', 'full'] as const).map((f) => ({
        value: f,
        label: t(`topology:rack.face.${f}`),
      })),
    },
    {
      key: 'notes',
      kind: 'textarea' as const,
      label: t('topology:facility.form.notes'),
      maxChars: 256,
    },
  ];

  const fieldsOf = (values: FormValues, keep: RackEntity | null) => {
    const entityId = values.entity_id ?? '';
    const choice = chosen.current.get(entityId);
    const entity: RackEntity | null =
      entityId === ''
        ? null
        : keep !== null && keep.id === entityId
          ? keep
          : {
              id: entityId,
              kind: choice?.kind ?? 'network_device',
              name: choice?.name ?? untrusted(entityId),
              health: 'unknown',
              figures: [],
            };
    const label = (values.label ?? '').trim();
    const notes = (values.notes ?? '').trim();
    return {
      uStart: Number(values.u_start),
      uSize: Number(values.u_size),
      face: values.face as Face,
      kind: values.kind as RackItem['kind'],
      label: label === '' ? null : untrusted(label),
      notes: notes === '' ? null : untrusted(notes),
      entity,
    };
  };

  const outcomeOf = (result: RackEdit) =>
    result.ok
      ? ({ kind: 'saved' } as const)
      : ({
          kind: 'field',
          field: result.problem === 'size' ? 'u_size' : 'u_start',
          reason: result.problem === 'overlap' ? 'overlap' : 'outside_rack',
        } as const);

  const firstFree = freeStarts(model, draft.items, 'front', 1)[0] ?? 1;
  const serverRows = [...(server?.byKey ?? [])];

  return (
    // The editor's shortcuts (undo, redo, copy, delete, ...) from wherever the focus is inside it;
    // the plan, the elevation and the buttons inside are the focus stops.
    <div
      className="facility-rack-editor"
      role="presentation"
      onKeyDown={onKeyDown}
      data-testid="facility-rack-editor"
      data-dirty={dirty}
    >
      <div
        className="facility-toolbar"
        role="toolbar"
        aria-label={t('topology:facilityEditor.tool.actions')}
      >
        <button
          type="button"
          className="control-button control-button--dense"
          onClick={() => {
            setDialog('mount');
          }}
          data-testid="facility-add-item"
        >
          {t('topology:facility.edit.addItem')}
        </button>
        {settings}
        <button
          type="button"
          className="control-button control-button--dense"
          disabled={!canUndo(session.history)}
          onClick={() => {
            setSession((s) => ({ ...s, history: undo(s.history) }));
          }}
          data-testid="facility-undo"
        >
          {t('topology:facilityEditor.action.undo')}
        </button>
        <button
          type="button"
          className="control-button control-button--dense"
          disabled={!canRedo(session.history)}
          onClick={() => {
            setSession((s) => ({ ...s, history: redo(s.history) }));
          }}
          data-testid="facility-redo"
        >
          {t('topology:facilityEditor.action.redo')}
        </button>
        <span className="topo-toolbar__spacer" />
        <span className="topo-toolbar__meta" role="status" data-testid="facility-changes">
          {dirty
            ? t('topology:facilityEditor.status.changes', { count: plan.ops.length })
            : t('topology:facilityEditor.status.clean')}
        </span>
        <button
          type="button"
          className="control-button control-button--dense"
          disabled={!dirty || busy}
          onClick={() => {
            setSession((s) => ({ ...s, history: startHistory(rackDraftOf(s.base)) }));
            setServer(null);
            setNotice(null);
          }}
          data-testid="facility-discard"
        >
          {t('topology:facilityEditor.action.discard')}
        </button>
        <button
          type="button"
          className="control-button control-button--dense"
          disabled={!dirty || busy}
          onClick={() => {
            void save(true);
          }}
          data-testid="facility-check"
        >
          {t('topology:facilityEditor.action.check')}
        </button>
        <button
          type="button"
          className="control-button control-button--dense control-button--primary"
          disabled={!dirty || busy}
          onClick={() => {
            void save(false);
          }}
          data-testid="facility-save"
        >
          {busy
            ? t('topology:facilityEditor.status.saving')
            : t('topology:facilityEditor.action.save')}
        </button>
        <button
          type="button"
          className="control-button control-button--dense"
          onClick={done}
          data-testid="facility-edit-done"
        >
          {t('topology:facilityEditor.action.done')}
        </button>
      </div>
      <p className="ndm-muted facility-editor__hint">
        {t('topology:facilityEditor.toolHint.rackSession')}
      </p>
      {rack.version > session.version ? (
        <Notice tone="muted" data-testid="facility-remote-change">
          {t('topology:facilityEditor.status.changedElsewhere')}
        </Notice>
      ) : null}
      {notice === null ? null : (
        <Notice
          tone={notice.tone}
          live={notice.tone === 'error' ? 'assertive' : 'polite'}
          onDismiss={() => {
            setNotice(null);
          }}
          actions={
            conflict !== null && notice.id === 'facility-conflict' ? (
              <>
                <button
                  type="button"
                  className="control-button"
                  onClick={discardMine}
                  data-testid="facility-conflict-discard"
                >
                  {t('topology:facilityEditor.conflict.discard')}
                </button>
                <button
                  type="button"
                  className="control-button control-button--primary"
                  onClick={reapply}
                  data-testid="facility-conflict-reapply"
                >
                  {t('topology:facilityEditor.conflict.reapply')}
                </button>
              </>
            ) : undefined
          }
          data-testid={notice.id}
        >
          {notice.text}
        </Notice>
      )}
      <div className="facility-body facility-body--room">
        <div className="facility-card">
          <div
            className="facility-palette"
            role="group"
            aria-label={t('topology:facilityEditor.device.title')}
            data-testid="facility-palette"
          >
            {DEVICE_TYPES.map((type) => (
              <button
                key={type.id}
                type="button"
                className="control-button control-button--dense facility-palette__type"
                draggable
                onDragStart={(event) => {
                  event.dataTransfer.setData(
                    FACILITY_DRAG_TYPE,
                    JSON.stringify({ type: 'device', id: type.id }),
                  );
                  event.dataTransfer.effectAllowed = 'copy';
                }}
                onClick={() => {
                  addDevice(type.id, null);
                }}
                data-testid="facility-device-type"
                data-type={type.id}
              >
                <span className="facility-palette__u">{type.uSize}U</span>{' '}
                {t(`topology:facilityEditor.device.${type.id}`)}
              </button>
            ))}
          </div>
          <p className="ndm-muted facility-props__hint">
            {t('topology:facilityEditor.device.pduNote')}
          </p>
          <RackElevation
            rack={model}
            items={draft.items}
            faces={faces}
            selectedId={selectedId}
            onSelect={(item) => {
              onSelect(item.id);
            }}
            editable
            onMove={(item, uStart) => {
              apply(changeRackItem(draft, model, item.id, { uStart }));
            }}
            onRefused={(reason) => {
              say('warn', refusalText(reason), 'facility-refused');
            }}
            onDropAt={onDropAt}
            figureLabels={figureLabels}
            data-testid="facility-rack-editor-elevation"
          />
        </div>
        <aside
          className="facility-card facility-editor__side"
          aria-label={t('topology:facility.item.title')}
        >
          {selected === null ? (
            <p className="ndm-muted">{t('topology:facility.item.none')}</p>
          ) : (
            <ItemPanel
              item={selected}
              units={t('topology:rack.units', {
                start: selected.uStart,
                end: selected.uStart + selected.uSize - 1,
              })}
              ports={null}
              actions={
                selected.hidden ? null : (
                  <>
                    <button
                      type="button"
                      className="control-button"
                      onClick={() => {
                        setDialog('item');
                      }}
                      data-testid="facility-item-settings"
                    >
                      {t('topology:facility.edit.rename')}
                    </button>
                    <button
                      type="button"
                      className="control-button"
                      onClick={() => {
                        apply(
                          changeRackItem(draft, model, selected.id, {
                            face: nextFace(selected.face),
                          }),
                        );
                      }}
                      aria-keyshortcuts="R"
                      data-testid="facility-item-face"
                    >
                      {t('topology:facilityEditor.action.face')}
                    </button>
                    <button
                      type="button"
                      className="control-button control-button--danger"
                      onClick={() => {
                        remove(selected.id);
                      }}
                      aria-keyshortcuts="Delete"
                      data-testid="facility-item-remove"
                    >
                      {t('topology:facilityEditor.action.remove')}
                    </button>
                  </>
                )
              }
            />
          )}
          {problems.size + serverRows.length > 0 ? (
            <div className="facility-props__problems" data-testid="facility-problems">
              <h3 className="facility-props__title">
                {t('topology:facilityEditor.props.problems', {
                  count: problems.size + serverRows.length,
                })}
              </h3>
              <ul>
                {[...problems].map(([id, reason]) => (
                  <li key={`l-${id}`}>
                    <button
                      type="button"
                      className="facility-link-button"
                      onClick={() => {
                        onSelect(id);
                      }}
                      data-testid="facility-problem"
                    >
                      <span aria-hidden="true">! </span>
                      {t('topology:rack.units', {
                        start: draft.items.find((i) => i.id === id)?.uStart ?? 0,
                        end:
                          (draft.items.find((i) => i.id === id)?.uStart ?? 0) +
                          (draft.items.find((i) => i.id === id)?.uSize ?? 1) -
                          1,
                      })}
                      {': '}
                      {reasonText(t, reason)}
                    </button>
                  </li>
                ))}
                {serverRows.flatMap(([id, list]) =>
                  list.map((r) => (
                    <li key={`s-${id}-${r.field}`}>
                      <button
                        type="button"
                        className="facility-link-button"
                        onClick={() => {
                          onSelect(id);
                        }}
                        data-testid="facility-problem"
                      >
                        <span aria-hidden="true">! </span>
                        {fieldText(t, r.field)}: {reasonText(t, r.reason)}
                      </button>
                    </li>
                  )),
                )}
              </ul>
            </div>
          ) : null}
          <UnplacedPanelWithMemory
            rack={model}
            items={draft.items}
            placed={placed}
            seen={unplacedSeen}
            onPlace={placeEntity}
          />
        </aside>
      </div>
      <FacilityForm
        open={dialog === 'mount'}
        title={t('topology:facility.edit.addItem')}
        fields={itemFields(true)}
        initial={{
          kind: 'device',
          entity_id: '',
          label: '',
          u_start: String(firstFree),
          u_size: '1',
          face: 'front',
          notes: '',
        }}
        onSubmit={(values) => {
          const result = addRackItem(draft, model, fieldsOf(values, null));
          if (result.ok) apply(result);
          return Promise.resolve(outcomeOf(result));
        }}
        onClose={() => {
          setDialog(null);
        }}
        data-testid="facility-item-form"
      />
      {dialog === 'item' && selected !== null ? (
        <FacilityForm
          open
          title={t('topology:facility.edit.rename')}
          fields={itemFields(selected.entity !== null)}
          initial={itemValues(selected)}
          initialEntity={entityChoiceOf(selected.entity)}
          onSubmit={(values) => {
            const result = changeRackItem(
              draft,
              model,
              selected.id,
              fieldsOf(values, selected.entity),
            );
            if (result.ok) apply(result);
            return Promise.resolve(outcomeOf(result));
          }}
          onClose={() => {
            setDialog(null);
          }}
          data-testid="facility-item-form"
        />
      ) : null}
      <LeaveDialog
        open={dialog === 'leave' || blocker.state === 'blocked'}
        changes={plan.ops.length}
        saving={busy}
        onStay={() => {
          leaving.current = null;
          setDialog(null);
          if (blocker.state === 'blocked') blocker.reset();
        }}
        onDiscard={() => {
          skipGuard.current = true;
          setSession((s) => ({ ...s, history: startHistory(rackDraftOf(s.base)) }));
          finishLeaving();
        }}
        onSave={() => {
          void save(false).then((ok) => {
            if (ok) {
              skipGuard.current = true;
              finishLeaving();
            } else {
              leaving.current = null;
              setDialog(null);
              if (blocker.state === 'blocked') blocker.reset();
            }
          });
        }}
      />
    </div>
  );
}

/** The unplaced panel, remembering the entries it showed so a drop can find them by id. */
function UnplacedPanelWithMemory({
  seen,
  ...props
}: Parameters<typeof UnplacedPanel>[0] & {
  readonly seen: RefObject<Map<string, FacilityUnplacedEntity>>;
}) {
  const onSeen = useCallback(
    (entries: readonly FacilityUnplacedEntity[]) => {
      for (const e of entries) seen.current.set(e.entity.id, e);
    },
    [seen],
  );
  return <UnplacedPanel {...props} onSeen={onSeen} />;
}
