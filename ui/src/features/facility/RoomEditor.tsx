// SPDX-License-Identifier: Apache-2.0
//
// The floor plan edit session (docs/26 4.2 .. 4.5, ADR-0011 C-328). Editing changes a draft of
// the room, never the server: tools (select, rack, rack row, and drawing an aisle, wall, cooling
// unit, UPS, pillar, door, PDU or other structure), the room template, the layout CSV, the
// properties panel (bulk edit), copy, paste and duplicate with the next rack names, undo and redo
// (100 steps; Ctrl+Z, Ctrl+Y, Ctrl+Shift+Z). One Save sends every change as one batch
// (`POST /facility/rooms/{roomId}/batch`, at most 500 operations: a larger draft is refused, never
// split); Check asks the server the same with `dry_run`. Refusals are marked on the objects they
// concern; a save refused because someone else saved meanwhile (409) opens the conflict dialog
// (mine next to current, reapply on top or discard). Leaving with unsaved changes asks in the
// screen (router blocker; the browser's own prompt only for closing the tab or reloading).
import { useEffect, useMemo, useRef, useState, type KeyboardEvent } from 'react';
import { useTranslation } from 'react-i18next';
import { useBlocker } from 'react-router';

import { isApiError } from '../../api/errors';
import {
  batchFacilityRoom,
  deleteFacilityRoom,
  getFacilityRoom,
  type FacilityRoom,
} from '../../api/facility';
import { Notice } from '../../components/Notice';
import { SafeText } from '../../components/SafeText';
import { Dialog } from '../custom-dashboards/Dialog';

import { ConflictDialog, LeaveDialog } from './EditorDialogs';
import { EditorPanel, RowToolPanel, type RackChange, type StructureChange } from './EditorPanel';
import { reasonText, structureName } from './editorText';
import {
  FloorEditor,
  type Cell,
  type EditorCommand,
  type EditorTool,
  type PreviewItem,
  type SelectMode,
} from './FloorEditor';
import { LayoutCsvDialog } from './LayoutCsvDialog';
import {
  emptyPlan,
  mapErrors,
  roomBatch,
  ROOM_BATCH_MAX_OPS,
  type MappedErrors,
} from './model/batch';
import { conflictRows, layoutProblems, rebase, type ConflictRow } from './model/conflict';
import {
  addItems,
  draftOf,
  moveItems,
  pasteItems,
  rackNames,
  removeItems,
  replaceItems,
  rotateItems,
  toNewItems,
  updateRacks,
  updateRoom,
  updateStructures,
  type DraftItem,
  type DraftRack,
  type EditResult,
  type NewItem,
  type RoomDraft,
} from './model/draft';
import { STRUCTURE_KINDS, type Facing, type FloorRack, type Rect } from './model/floor';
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
import { nextNames } from './model/naming';
import {
  defaultFacing,
  extendRow,
  rowFromLine,
  rowProblems,
  rowRacks,
  type RowSpec,
} from './model/rowTool';
import { TemplateDialog } from './TemplateDialog';

import '../custom-dashboards/customDashboards.css';
import './facility.css';

export interface RoomEditorProps {
  readonly room: FacilityRoom;
  /** Leave the editor (nothing unsaved any more). */
  readonly onClose: () => void;
  /** After a save: refresh the room's reads. */
  readonly onSaved: () => Promise<void>;
  readonly onRoomDeleted: () => void;
  readonly describeRack: (rack: FloorRack) => string;
  /** The object to point out (find). */
  readonly foundKey?: string | null;
}

interface Session {
  readonly base: RoomDraft;
  readonly version: number;
  readonly history: History<RoomDraft>;
}

type Notice_ = {
  readonly tone: 'info' | 'warn' | 'error' | 'success';
  readonly text: string;
  readonly id: string;
};

/** Marks the tool in use (besides its pressed state and frame): not colour alone. */
const TOOL_ON_GLYPH = '●';

type DialogKind = 'template' | 'csv' | 'conflict' | 'leave' | 'deleteRoom' | null;

const DRAW_TOOLS = STRUCTURE_KINDS;
const TOOL_KEYS: Readonly<Record<string, EditorTool>> = { v: 'select', k: 'rack', w: 'row' };

function startSession(room: FacilityRoom): Session {
  const base = draftOf(room);
  return { base, version: room.version, history: startHistory(base) };
}

function isTextField(target: EventTarget | null): boolean {
  const el = target as HTMLElement | null;
  if (el === null || typeof el.tagName !== 'string') return false;
  const tag = el.tagName.toLowerCase();
  return tag === 'input' || tag === 'textarea' || tag === 'select' || el.isContentEditable;
}

const DEFAULT_ROW: RowSpec = {
  prefix: '',
  row: 'A',
  digits: 2,
  start: 1,
  count: 10,
  x: 0,
  y: 0,
  direction: 'horizontal',
  facing: 'S',
  depth: 1,
  uHeight: 42,
};

export function RoomEditor({
  room,
  onClose,
  onSaved,
  onRoomDeleted,
  describeRack,
  foundKey = null,
}: RoomEditorProps) {
  const { t } = useTranslation(['common', 'topology']);
  const [session, setSession] = useState<Session>(() => startSession(room));
  const [selection, setSelection] = useState<ReadonlySet<string>>(new Set());
  const [tool, setTool] = useState<EditorTool>('select');
  const [rackFacing, setRackFacing] = useState<Facing>('S');
  const [row, setRow] = useState<RowSpec>(DEFAULT_ROW);
  const [clipboard, setClipboard] = useState<readonly NewItem[]>([]);
  const [server, setServer] = useState<MappedErrors | null>(null);
  const [notice, setNotice] = useState<Notice_ | null>(null);
  const [dialog, setDialog] = useState<DialogKind>(null);
  const [conflict, setConflict] = useState<{
    current: RoomDraft;
    version: number;
    rows: ConflictRow[];
  } | null>(null);
  const [busy, setBusy] = useState<'save' | 'check' | 'conflict' | 'delete' | null>(null);
  const leaving = useRef<'close' | null>(null);
  const skipGuard = useRef(false);

  const draft = session.history.present;
  const plan = useMemo(() => roomBatch(session.base, draft, session.version), [session, draft]);
  const changes = plan.ops.length + (plan.room === null ? 0 : 1);
  const dirty = changes > 0;
  const layout = useMemo(() => layoutProblems(draft), [draft]);

  const problems = useMemo(() => {
    const out = new Map<string, string>(layout);
    for (const [key, list] of server?.byKey ?? []) {
      const first = list[0];
      if (first !== undefined && !out.has(key)) out.set(key, first.reason);
    }
    return out;
  }, [layout, server]);

  // Leaving with unsaved changes: an in-screen dialog for links and the back button; the
  // browser's own prompt only when the tab closes or reloads (the one thing a page may not stop).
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

  const say = (tone: Notice_['tone'], text: string, id = 'facility-notice'): void => {
    setNotice({ tone, text, id });
  };

  const refusal = (problem: string): string =>
    problem === 'name'
      ? t('topology:facilityEditor.refused.name')
      : t('topology:facilityEditor.refused.place', { reason: reasonText(t, problem) });

  /** A new present state (one undo step); server marks of changed objects are dropped. */
  const change = (next: RoomDraft, select?: readonly string[]): void => {
    setSession((s) => ({ ...s, history: commit(s.history, next) }));
    if (select !== undefined) setSelection(new Set(select));
    if (server !== null) {
      const before = new Map(draft.items.map((i) => [i.key, i]));
      const now = new Map(next.items.map((i) => [i.key, i]));
      const byKey = new Map([...server.byKey].filter(([key]) => before.get(key) === now.get(key)));
      setServer({ ...server, byKey });
    }
    setNotice(null);
  };

  const apply = (result: EditResult, select?: readonly string[]): boolean => {
    if (!result.ok) {
      say('warn', refusal(result.problem), 'facility-refused');
      return false;
    }
    change(result.draft, select ?? undefined);
    return true;
  };

  const selected = draft.items.filter((i) => selection.has(i.key));

  // ------------------------------------------------------------------------------------------
  // Commands
  // ------------------------------------------------------------------------------------------

  const copy = (): void => {
    if (selected.length === 0) return;
    setClipboard(toNewItems(selected));
    say('info', t('topology:facilityEditor.status.copied', { count: selected.length }));
  };
  const paste = (clip: readonly NewItem[]): void => {
    if (clip.length === 0) return;
    const result = pasteItems(draft, clip);
    if (result === null) return;
    if (result.ok) apply(result, result.keys);
    else say('warn', t('topology:facilityEditor.refused.noRoom'), 'facility-refused');
  };
  const removeSelected = (): void => {
    if (selected.length === 0) return;
    change(removeItems(draft, [...selection]), []);
  };
  const rotateSelected = (): void => {
    if (selected.length > 0) apply(rotateItems(draft, [...selection]));
  };
  const extendSelectedRow = (): void => {
    const racks = selected.filter((i): i is DraftRack => i.kind === 'rack');
    const more = extendRow(racks, racks.length === 1 ? 1 : racks.length);
    if (more === null) {
      say('warn', t('topology:facilityEditor.refused.notRow'), 'facility-refused');
      return;
    }
    const result = addItems(draft, more);
    if (result.ok) apply(result, result.keys);
    else say('warn', refusal(result.problem), 'facility-refused');
  };
  const doUndo = (): void => {
    setSession((s) => ({ ...s, history: undo(s.history) }));
    setNotice(null);
  };
  const doRedo = (): void => {
    setSession((s) => ({ ...s, history: redo(s.history) }));
    setNotice(null);
  };

  const onCommand = (command: EditorCommand): void => {
    switch (command) {
      case 'rotate':
        rotateSelected();
        return;
      case 'delete':
        removeSelected();
        return;
      case 'selectAll':
        setSelection(new Set(draft.items.map((i) => i.key)));
        return;
      case 'clear':
        setSelection(new Set());
        if (tool !== 'select') setTool('select');
        return;
    }
  };

  const onKeyDown = (event: KeyboardEvent<HTMLDivElement>): void => {
    if (isTextField(event.target) || dialog !== null) return;
    const history = historyKey(event);
    if (history !== null) {
      event.preventDefault();
      if (history === 'undo') doUndo();
      else doRedo();
      return;
    }
    const mod = event.ctrlKey || event.metaKey;
    const key = event.key.toLowerCase();
    if (mod && key === 'c') {
      event.preventDefault();
      copy();
    } else if (mod && key === 'v') {
      event.preventDefault();
      paste(clipboard);
    } else if (mod && key === 'd') {
      event.preventDefault();
      paste(toNewItems(selected));
    } else if (!mod && !event.altKey && !event.shiftKey && TOOL_KEYS[key] !== undefined) {
      setTool(TOOL_KEYS[key] ?? 'select');
    }
  };

  const onSelect = (keys: readonly string[], mode: SelectMode): void => {
    if (mode === 'replace') {
      setSelection(new Set(keys));
      return;
    }
    const next = new Set(selection);
    for (const key of keys) {
      if (mode === 'toggle' && next.has(key)) next.delete(key);
      else next.add(key);
    }
    setSelection(next);
  };

  const nextRackName = (): string => {
    const names = rackNames(draft);
    const last = [...draft.items].reverse().find((i): i is DraftRack => i.kind === 'rack');
    return nextNames(names, [last?.name ?? `${row.prefix}${row.row}00`])[0] ?? 'R01';
  };

  const onDraw = (rect: Rect): void => {
    if (tool === 'rack') {
      const result = addItems(draft, [
        { kind: 'rack', name: nextRackName(), ...rect, facing: rackFacing, uHeight: row.uHeight },
      ]);
      if (result.ok) apply(result, result.keys);
      else say('warn', refusal(result.problem), 'facility-refused');
      return;
    }
    if (tool === 'select' || tool === 'row') return;
    const result = addItems(draft, [{ kind: 'structure', structure: tool, ...rect }]);
    if (result.ok) apply(result, result.keys);
    else say('warn', refusal(result.problem), 'facility-refused');
  };

  const onRowLine = (from: Cell, to: Cell): void => {
    const line = rowFromLine(from, to);
    setRow((r) => ({
      ...r,
      x: line.x,
      y: line.y,
      ...(from.x === to.x && from.y === to.y
        ? {}
        : { direction: line.direction, count: line.count, facing: defaultFacing(line.direction) }),
    }));
  };

  const rowPreview = useMemo(() => {
    if (tool !== 'row') return { items: [] as PreviewItem[], fit: 0 };
    const racks = rowRacks(row);
    const issues = rowProblems(racks, draft);
    return {
      items: racks.map((r, i): PreviewItem => ({ ...r, problem: issues[i] ?? null })),
      fit: issues.filter((p) => p === null).length,
    };
  }, [tool, row, draft]);

  const addRow = (): void => {
    const result = addItems(draft, rowRacks(row));
    if (!apply(result, result.ok ? result.keys : undefined)) return;
    // The next row continues after this one.
    setRow((r) => ({
      ...r,
      row: /^[A-Y]$/.test(r.row) ? String.fromCharCode(r.row.charCodeAt(0) + 1) : r.row,
      y: r.direction === 'horizontal' ? Math.min(39, r.y + r.depth + 1) : r.y,
      x: r.direction === 'vertical' ? Math.min(59, r.x + r.depth + 1) : r.x,
    }));
  };

  // ------------------------------------------------------------------------------------------
  // Save, check, conflict
  // ------------------------------------------------------------------------------------------

  const finishLeaving = (): void => {
    const closing = leaving.current === 'close';
    leaving.current = null;
    setDialog(null);
    if (blocker.state === 'blocked') {
      blocker.proceed();
    } else if (closing) {
      onClose();
    }
  };

  const save = async (dryRun: boolean): Promise<boolean> => {
    if (emptyPlan(plan)) {
      say('info', t('topology:facilityEditor.save.nothing'), 'facility-saved');
      return true;
    }
    if (layout.size > 0) {
      say(
        'error',
        t('topology:facilityEditor.save.layout', { count: layout.size }),
        'facility-save-problem',
      );
      setSelection(new Set(layout.keys()));
      return false;
    }
    if (plan.ops.length > ROOM_BATCH_MAX_OPS) {
      say(
        'error',
        t('topology:facilityEditor.save.tooMany', {
          count: plan.ops.length,
          max: ROOM_BATCH_MAX_OPS,
        }),
        'facility-save-problem',
      );
      return false;
    }
    setBusy(dryRun ? 'check' : 'save');
    try {
      const result = (
        await batchFacilityRoom(room.id, {
          ops: plan.ops,
          ...(plan.room === null ? {} : { room: plan.room }),
          ...(dryRun ? { dry_run: true } : {}),
        })
      ).data;
      setServer(null);
      const counts = {
        created: result.counts.created,
        updated: result.counts.updated,
        deleted: result.counts.deleted,
      };
      if (dryRun || result.room === null) {
        say('success', t('topology:facilityEditor.save.checked', counts), 'facility-checked');
        return true;
      }
      const saved = result.room;
      const ids = new Map(result.created.map((c) => [c.ref ?? '', c.id]));
      setSession(startSession(saved));
      setSelection(new Set([...selection].map((key) => ids.get(key) ?? key)));
      say('success', t('topology:facilityEditor.save.saved', counts), 'facility-saved');
      await onSaved();
      return true;
    } catch (error) {
      if (isApiError(error) && error.status === 409 && error.code === 'version_conflict') {
        await openConflict();
        return false;
      }
      if (
        isApiError(error) &&
        error.details.length > 0 &&
        (error.status === 400 || error.status === 409)
      ) {
        const mapped = mapErrors(error.details, plan.opKeys);
        setServer(mapped);
        setSelection(new Set(mapped.byKey.keys()));
        const general = mapped.general[0];
        say(
          'error',
          error.code === 'limit_exceeded' && general !== undefined
            ? t('topology:facilityEditor.save.limit', { reason: reasonText(t, general.reason) })
            : t('topology:facilityEditor.save.refused', {
                count: mapped.byKey.size + (mapped.room.length > 0 ? 1 : 0),
              }),
          'facility-save-problem',
        );
        return false;
      }
      say('error', t('topology:facilityEditor.save.failed'), 'facility-save-problem');
      return false;
    } finally {
      setBusy(null);
    }
  };

  const openConflict = async (): Promise<void> => {
    setBusy('conflict');
    try {
      const current = (await getFacilityRoom(room.id)).data;
      const currentDraft = draftOf(current);
      setConflict({
        current: currentDraft,
        version: current.version,
        rows: conflictRows(session.base, draft, currentDraft),
      });
      setDialog('conflict');
      say('error', t('topology:facilityEditor.conflict.notice'), 'facility-conflict');
    } catch {
      say('error', t('topology:facilityEditor.save.failed'), 'facility-save-problem');
    } finally {
      setBusy(null);
    }
  };

  const reapply = (): void => {
    if (conflict === null) return;
    const merged = rebase(session.base, draft, conflict.current);
    // The other side's state is the new base: undo cannot bring their changes back by accident.
    setSession({
      base: conflict.current,
      version: conflict.version,
      history: startHistory(merged.draft),
    });
    setServer(null);
    setConflict(null);
    setDialog(null);
    const problemsAfter = layoutProblems(merged.draft);
    setSelection(new Set(problemsAfter.keys()));
    say(
      problemsAfter.size > 0 || merged.dropped.length > 0 ? 'warn' : 'info',
      [
        t('topology:facilityEditor.conflict.reapplied'),
        merged.dropped.length > 0
          ? t('topology:facilityEditor.conflict.dropped', { count: merged.dropped.length })
          : '',
        problemsAfter.size > 0
          ? t('topology:facilityEditor.save.layout', { count: problemsAfter.size })
          : '',
      ]
        .filter((s) => s !== '')
        .join(' '),
      'facility-conflict-reapplied',
    );
  };

  const discardMine = (): void => {
    if (conflict === null) return;
    setSession({
      base: conflict.current,
      version: conflict.version,
      history: startHistory(conflict.current),
    });
    setServer(null);
    setConflict(null);
    setDialog(null);
    setSelection(new Set());
    say('info', t('topology:facilityEditor.conflict.discarded'), 'facility-conflict-discarded');
    void onSaved();
  };

  const discardAll = (): void => {
    setSession((s) => ({ ...s, history: startHistory(s.base) }));
    setServer(null);
    setSelection(new Set());
    setNotice(null);
  };

  const done = (): void => {
    if (!dirty) {
      onClose();
      return;
    }
    leaving.current = 'close';
    setDialog('leave');
  };

  // ------------------------------------------------------------------------------------------
  // Properties panel edits
  // ------------------------------------------------------------------------------------------

  const onRacks = (fields: RackChange): void => {
    if (fields.name !== undefined) {
      const others = rackNames(draft, selection);
      if (others.some((n) => n.toLowerCase() === String(fields.name).toLowerCase())) {
        say('warn', t('topology:facilityEditor.refused.name'), 'facility-refused');
        return;
      }
    }
    apply(updateRacks(draft, [...selection], fields));
  };
  const onStructures = (fields: StructureChange): void => {
    apply(updateStructures(draft, [...selection], fields));
  };
  const onRoom = (fields: Parameters<typeof updateRoom>[1]): void => {
    apply(updateRoom(draft, fields));
  };

  const describe = (item: DraftItem): string =>
    item.kind === 'rack'
      ? describeRack({
          kind: 'rack',
          id: item.key,
          name: item.name,
          x: item.x,
          y: item.y,
          w: item.w,
          h: item.h,
          facing: item.facing,
          health: item.health,
          down: item.down,
          warning: item.warning,
          version: item.version ?? 0,
        })
      : structureName(t, item.structure);

  const toolButton = (value: EditorTool, label: string, shortcut?: string) => (
    <button
      key={value}
      type="button"
      className={`control-button control-button--dense facility-tool${tool === value ? ' facility-tool--on' : ''}`}
      aria-pressed={tool === value}
      aria-keyshortcuts={shortcut}
      onClick={() => {
        setTool(value);
      }}
      data-testid={`facility-tool-${value}`}
    >
      {tool === value ? <span aria-hidden="true">{TOOL_ON_GLYPH} </span> : null}
      {label}
    </button>
  );

  const generalProblems = server?.general ?? [];
  // Someone saved the room since this session read it (the 15 s refresh brings the new version).
  const changedElsewhere = room.version > session.version;

  return (
    // The editor's shortcuts (undo, redo, copy, delete, ...) from wherever the focus is inside it;
    // the plan, the elevation and the buttons inside are the focus stops.
    <div
      className="facility-editor"
      role="presentation"
      onKeyDown={onKeyDown}
      data-testid="facility-editor"
      data-dirty={dirty}
    >
      <div
        className="facility-toolbar facility-editor__tools"
        role="toolbar"
        aria-label={t('topology:facilityEditor.tool.label')}
      >
        <div
          className="facility-editor__group"
          role="group"
          aria-label={t('topology:facilityEditor.tool.label')}
        >
          {toolButton('select', t('topology:facilityEditor.tool.select'), 'V')}
          {toolButton('rack', t('topology:facilityEditor.tool.rack'), 'K')}
          {toolButton('row', t('topology:facilityEditor.tool.row'), 'W')}
        </div>
        <div
          className="facility-editor__group"
          role="group"
          aria-label={t('topology:facilityEditor.tool.draw')}
        >
          {DRAW_TOOLS.map((kind) => toolButton(kind, structureName(t, kind)))}
        </div>
        <div
          className="facility-editor__group"
          role="group"
          aria-label={t('topology:facilityEditor.tool.actions')}
        >
          <button
            type="button"
            className="control-button control-button--dense"
            disabled={!canUndo(session.history)}
            onClick={doUndo}
            aria-keyshortcuts="Control+Z"
            data-testid="facility-undo"
          >
            {t('topology:facilityEditor.action.undo')}
          </button>
          <button
            type="button"
            className="control-button control-button--dense"
            disabled={!canRedo(session.history)}
            onClick={doRedo}
            aria-keyshortcuts="Control+Y"
            data-testid="facility-redo"
          >
            {t('topology:facilityEditor.action.redo')}
          </button>
          <button
            type="button"
            className="control-button control-button--dense"
            onClick={() => {
              setDialog('template');
            }}
            data-testid="facility-template-open"
          >
            {t('topology:facilityEditor.action.template')}
          </button>
          <button
            type="button"
            className="control-button control-button--dense"
            onClick={() => {
              setDialog('csv');
            }}
            data-testid="facility-layout-csv-open"
          >
            {t('topology:facilityEditor.action.csv')}
          </button>
        </div>
        <span className="topo-toolbar__spacer" />
        <div
          className="facility-editor__group"
          role="group"
          aria-label={t('topology:facilityEditor.tool.session')}
        >
          <span className="topo-toolbar__meta" role="status" data-testid="facility-changes">
            {dirty
              ? t('topology:facilityEditor.status.changes', { count: changes })
              : t('topology:facilityEditor.status.clean')}
          </span>
          <button
            type="button"
            className="control-button control-button--dense"
            disabled={!dirty || busy !== null}
            onClick={discardAll}
            data-testid="facility-discard"
          >
            {t('topology:facilityEditor.action.discard')}
          </button>
          <button
            type="button"
            className="control-button control-button--dense"
            disabled={!dirty || busy !== null}
            onClick={() => {
              void save(true);
            }}
            data-testid="facility-check"
          >
            {busy === 'check'
              ? t('topology:facilityEditor.status.checking')
              : t('topology:facilityEditor.action.check')}
          </button>
          <button
            type="button"
            className="control-button control-button--dense control-button--primary"
            disabled={!dirty || busy !== null}
            onClick={() => {
              void save(false);
            }}
            data-testid="facility-save"
          >
            {busy === 'save'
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
      </div>
      <p className="ndm-muted facility-editor__hint" data-testid="facility-tool-hint">
        {t(
          `topology:facilityEditor.toolHint.${tool === 'select' || tool === 'rack' || tool === 'row' ? tool : 'draw'}`,
        )}
      </p>
      {changedElsewhere ? (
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
          data-testid={notice.id}
        >
          {notice.text}
          {generalProblems.length > 0 && notice.id === 'facility-save-problem' ? (
            <ul>
              {generalProblems.map((p) => (
                <li key={`${p.field}-${p.reason}`}>{reasonText(t, p.reason)}</li>
              ))}
            </ul>
          ) : null}
        </Notice>
      )}
      <div className="facility-editor__body">
        <div className="facility-card facility-editor__plan">
          <FloorEditor
            draft={draft}
            selection={selection}
            tool={tool}
            problems={problems}
            preview={rowPreview.items}
            foundKey={foundKey}
            onSelect={onSelect}
            onMove={(keys, dx, dy) => {
              apply(moveItems(draft, keys, dx, dy));
            }}
            onResize={(key, rect) => {
              const item = draft.items.find((i) => i.key === key);
              if (item !== undefined) apply(replaceItems(draft, [{ ...item, ...rect }]));
            }}
            onDraw={onDraw}
            onRowLine={onRowLine}
            onCommand={onCommand}
            label={t('topology:facilityEditor.plan.label')}
            describe={describe}
          />
          <p className="ndm-muted facility-editor__legend">
            <span aria-hidden="true">! </span>
            {t('topology:facilityEditor.plan.legend')}
          </p>
        </div>
        <aside
          className="facility-card facility-editor__side"
          aria-label={t('topology:facilityEditor.props.title')}
        >
          {tool === 'row' ? (
            <RowToolPanel spec={row} onChange={setRow} fit={rowPreview.fit} onAdd={addRow} />
          ) : tool === 'rack' ? (
            <div className="facility-props" data-testid="facility-rack-tool">
              <h3 className="facility-props__title">{t('topology:facilityEditor.tool.rack')}</h3>
              <p className="ndm-muted facility-props__hint">
                {t('topology:facilityEditor.toolHint.rack')}
              </p>
              <label className="cdash-field__label" htmlFor="facility-rack-tool-facing">
                {t('topology:facilityEditor.field.facing')}
              </label>
              <select
                id="facility-rack-tool-facing"
                className="ndm-input"
                value={rackFacing}
                onChange={(event) => {
                  setRackFacing(event.target.value as Facing);
                }}
                data-testid="facility-rack-tool-facing"
              >
                {(['N', 'E', 'S', 'W'] as const).map((f) => (
                  <option key={f} value={f}>
                    {t(`topology:facility.form.facings.${f}`)}
                  </option>
                ))}
              </select>
              <p className="ndm-muted facility-props__hint">
                {t('topology:facilityEditor.props.nextName')} <SafeText value={nextRackName()} />
              </p>
            </div>
          ) : (
            <EditorPanel
              room={draft.room}
              selected={selected}
              refusals={server?.byKey ?? new Map()}
              roomRefusals={server?.room ?? []}
              onRoom={onRoom}
              onRacks={onRacks}
              onStructures={onStructures}
              onRotate={rotateSelected}
              onDuplicate={() => {
                paste(toNewItems(selected));
              }}
              onDelete={removeSelected}
              onExtendRow={extendSelectedRow}
              canDeleteRoom
              onDeleteRoom={() => {
                setDialog('deleteRoom');
              }}
            />
          )}
          {problems.size > 0 ? (
            <div className="facility-props__problems" data-testid="facility-problems">
              <h3 className="facility-props__title">
                {t('topology:facilityEditor.props.problems', { count: problems.size })}
              </h3>
              <ul>
                {[...problems].slice(0, 20).map(([key, reason]) => {
                  const item = draft.items.find((i) => i.key === key);
                  if (item === undefined) return null;
                  return (
                    <li key={key}>
                      <button
                        type="button"
                        className="facility-link-button"
                        onClick={() => {
                          setTool('select');
                          setSelection(new Set([key]));
                        }}
                        data-testid="facility-problem"
                        data-key={key}
                      >
                        <span aria-hidden="true">! </span>
                        {item.kind === 'rack' ? (
                          <SafeText value={item.name} />
                        ) : (
                          structureName(t, item.structure)
                        )}
                        {': '}
                        {reasonText(t, reason)}
                      </button>
                    </li>
                  );
                })}
              </ul>
            </div>
          ) : null}
          <details className="facility-editor__keys">
            <summary>{t('topology:facilityEditor.plan.keysTitle')}</summary>
            <p className="ndm-muted">{t('topology:facilityEditor.plan.help')}</p>
          </details>
        </aside>
      </div>
      <TemplateDialog
        open={dialog === 'template'}
        existing={draft.items.length}
        minimum={{ cols: draft.room.cols, rows: draft.room.rows }}
        onApply={(tpl) => {
          const cleared: RoomDraft = {
            ...draft,
            room: { ...draft.room, cols: tpl.cols, rows: tpl.rows },
            items: [],
          };
          const result = addItems(cleared, tpl.items);
          if (result.ok) {
            change(result.draft, []);
            say(
              'success',
              t('topology:facilityEditor.template.applied', { count: tpl.items.length }),
              'facility-template-applied',
            );
          } else {
            say('warn', refusal(result.problem), 'facility-refused');
          }
          setDialog(null);
        }}
        onClose={() => {
          setDialog(null);
        }}
      />
      {dialog === 'csv' ? (
        <LayoutCsvDialog
          open
          draft={draft}
          fileName="floor-layout.csv"
          onLoad={(result) => {
            if (result.draft !== null) {
              change(result.draft, []);
              say(
                'success',
                t('topology:facilityEditor.csv.loaded', { ...result.counts }),
                'facility-layout-csv-loaded',
              );
            }
            setDialog(null);
          }}
          onClose={() => {
            setDialog(null);
          }}
        />
      ) : null}
      <ConflictDialog
        open={dialog === 'conflict' && conflict !== null}
        rows={conflict?.rows ?? []}
        busy={busy !== null}
        onReapply={reapply}
        onDiscard={discardMine}
        onClose={() => {
          setDialog(null);
        }}
      />
      <LeaveDialog
        open={dialog === 'leave' || blocker.state === 'blocked'}
        changes={changes}
        saving={busy !== null}
        onStay={() => {
          leaving.current = null;
          setDialog(null);
          if (blocker.state === 'blocked') blocker.reset();
        }}
        onDiscard={() => {
          skipGuard.current = true;
          discardAll();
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
      <Dialog
        open={dialog === 'deleteRoom'}
        title={t('topology:facilityEditor.action.deleteRoom')}
        onClose={() => {
          setDialog(null);
        }}
        size="narrow"
        data-testid="facility-room-delete-dialog"
        footer={
          <>
            <button
              type="button"
              className="control-button"
              onClick={() => {
                setDialog(null);
              }}
            >
              {t('topology:facilityEditor.leave.stay')}
            </button>
            <button
              type="button"
              className="control-button control-button--danger"
              disabled={busy !== null}
              onClick={() => {
                setBusy('delete');
                void deleteFacilityRoom(room.id, session.version).then(
                  () => {
                    skipGuard.current = true;
                    setBusy(null);
                    setDialog(null);
                    onRoomDeleted();
                  },
                  (error: unknown) => {
                    setBusy(null);
                    setDialog(null);
                    say(
                      'error',
                      isApiError(error) && error.status === 409
                        ? t('topology:facilityEditor.conflict.notice')
                        : t('topology:facilityEditor.save.failed'),
                      'facility-save-problem',
                    );
                  },
                );
              }}
              data-testid="facility-room-delete-confirm"
            >
              {t('topology:facilityEditor.action.deleteRoom')}
            </button>
          </>
        }
      >
        <p>
          <strong>
            <SafeText value={draft.room.name} />
          </strong>
        </p>
        <p>{t('topology:facility.edit.deleteRoomConfirm')}</p>
      </Dialog>
    </div>
  );
}
