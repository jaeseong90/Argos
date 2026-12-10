// SPDX-License-Identifier: Apache-2.0
//
// The topology map screen without its data source (docs/25 §2, §5, ADR-0011 C-322): the map choice
// (every visible device, or a saved map), the device search that centres the map on the best match
// (Enter opens it, "next" walks the matches), "problems only", the refresh time with a stale band
// when the last refresh failed, the canvas with its legend, and the side panel of the selected
// device or link. Operators and administrators arrange a saved map: drag a device (or Shift +
// arrows), "Automatic layout" puts every device back, "Save layout" writes the positions with the
// map's version; a version conflict keeps the screen as it is and offers a reload.
//
// The positions come from the automatic layout of the whole graph (so "problems only" keeps every
// device where it was) merged with the map's saved positions on a manual map; devices without a
// saved place are marked "new".
//
// Map tools (docs/26 §3.3 and §3.4, ADR-0011 C-327):
//   - Impact range: a selected device offers "If this device stops"; a device that is down or not
//     responding shows it at once. The map highlights the affected nodes and links (rings and a
//     dashed halo, the rest dimmed) and the panel lists them with the root they were computed from.
//   - Manual links: operators draw a link (pick two devices on the map, then the interfaces and a
//     description); the link panel lists the manual links of a pair to change or delete them.
//   - The editor of a saved map: area boxes, text notes, sub-map nodes, utilisation labels,
//     multi-select (click with Shift or Ctrl/⌘, marquee), moving the selection together, undo and
//     redo (Ctrl/⌘ + Z, Ctrl/⌘ + Y or Ctrl/⌘ + Shift + Z, 100 steps), and one save of the layout
//     and the annotations with the map's version. The screen tells its container when the editor
//     holds unsaved changes (the leave guard lives in the routed page).
import {
  useCallback,
  useEffect,
  useMemo,
  useReducer,
  useRef,
  useState,
  type ReactNode,
} from 'react';
import { useTranslation } from 'react-i18next';

import type { TopologyAnnotationsRequest } from '../../api/topology';
import { untrusted, type Untrusted } from '../../api/untrusted';
import { EmptyState } from '../../components/EmptyState';
import { Notice } from '../../components/Notice';
import { SafeText } from '../../components/SafeText';
import { Select } from '../../components/Select';
import { useFormat } from '../../i18n/format';

import { useTopologyWords } from './labels';
import { ManualLinkDialog, type ManualLinkTarget } from './ManualLinkDialog';
import {
  annotationKey,
  annotationProblems,
  annotationsRequestOf,
  countOf,
  MAX_ANNOTATIONS,
  NEW_AREA,
  newAnnotationId,
  NO_ANNOTATIONS,
  type AnnotationKind,
  type AnnotationProblem,
  type MapAnnotations,
  type SubmapState,
} from './model/annotations';
import {
  allKeys,
  editorReducer,
  initialEditor,
  keysInRect,
  sameDoc,
  withoutAnnotations,
  type EditorAction,
  type EditorDoc,
  type EditorState,
} from './model/editor';
import {
  bundleLinks,
  graphCounts,
  nodeHasProblem,
  linkHasProblem,
  pairKey,
  problemsOnly,
  searchNodes,
  type LinkBundle,
  type TopoGraph,
  type TopoNode,
} from './model/graph';
import { impactHighlight, offersImpact } from './model/impact';
import { autoLayout, layoutToSave, mergePositions, snapToGrid, type Point } from './model/layout';
import type { ManualDevice } from './model/manualLinks';
import {
  TopologyCanvas,
  type CanvasEditor,
  type TopoSelection,
  type VisibleArea,
} from './TopologyCanvas';
import { TopologyEditorPanel } from './TopologyEditorPanel';
import { TopologyImpactSection } from './TopologyImpactSection';
import { TopologyLegend } from './TopologyLegend';
import { TopologyPanel, type LinkDetailRead } from './TopologyPanel';
import { useTopologyImpact } from './useTopologyImpact';

import './topology.css';

/** A saved map as the screen uses it. */
export interface TopologyMapInfo {
  readonly id: string;
  readonly name: Untrusted;
  readonly layoutMode: 'auto' | 'manual';
  readonly layout: ReadonlyMap<string, Point>;
  readonly version: number;
  /** Area boxes, text notes, sub-map nodes and the utilisation labels switch (C-327). */
  readonly annotations?: MapAnnotations;
  /** The state of each sub-map node's map, by sub-map node id. */
  readonly submaps?: ReadonlyMap<string, SubmapState>;
}

/** A saved map in the map choice. */
export interface TopologyMapChoice {
  readonly id: string;
  readonly name: Untrusted;
}

export interface LayoutSave {
  readonly layoutMode: 'auto' | 'manual';
  readonly layout: Record<string, [number, number]>;
  readonly version: number;
  /** The map's annotations as the editor leaves them; absent: the map has none (C-327). */
  readonly annotations?: TopologyAnnotationsRequest;
}

/** `invalid`: the server refused part of the map (a sub-map's map was deleted meanwhile, …). */
export type SaveOutcome = 'saved' | 'conflict' | 'failed' | 'invalid';

/** The value of the map choice for "every device". */
export const ALL_DEVICES = '';

export interface TopologyViewProps {
  readonly graph: TopoGraph;
  readonly map: TopologyMapInfo | null;
  readonly maps: readonly TopologyMapChoice[];
  readonly onMapChange: (mapId: string | null) => void;
  readonly q: string;
  readonly onQuery: (q: string) => void;
  readonly problems: boolean;
  readonly onProblems: (on: boolean) => void;
  readonly selection: TopoSelection | null;
  readonly onSelect: (selection: TopoSelection | null) => void;
  readonly linkDetail: LinkDetailRead | null;
  /** When the shown data was read (ms), null before the first answer. */
  readonly updatedAt: number | null;
  /** The last refresh failed: the map shows the last data under a stale band. */
  readonly refreshFailed: boolean;
  readonly canEdit: boolean;
  readonly canRegister: boolean;
  readonly onSaveLayout: (save: LayoutSave) => Promise<SaveOutcome>;
  readonly onReload: () => void;
  /** Buttons at the right of the toolbar (map settings). */
  readonly actions?: ReactNode;
  /** Told when the editor starts or stops holding unsaved changes (the leave guard). */
  readonly onDirtyChange?: (dirty: boolean) => void;
}

interface EditSession {
  /** The document when editing began (unsaved changes = the document differs from it). */
  readonly base: EditorDoc;
  readonly state: EditorState;
}

type SessionAction =
  { readonly type: 'start'; readonly doc: EditorDoc } | { readonly type: 'stop' } | EditorAction;

function sessionReducer(session: EditSession | null, action: SessionAction): EditSession | null {
  if (action.type === 'start') return { base: action.doc, state: initialEditor(action.doc) };
  if (action.type === 'stop') return null;
  if (session === null) return null;
  const state = editorReducer(session.state, action);
  return state === session.state ? session : { ...session, state };
}

/** Drawing a manual link: the first device once it is picked. */
interface Drawing {
  readonly a: ManualDevice | null;
  readonly problem: 'unmanaged' | 'same' | null;
}

/** A keyboard event typed into a field (the editor's shortcuts leave those alone). */
function inField(target: EventTarget | null): boolean {
  if (!(target instanceof HTMLElement)) return false;
  return (
    target.closest('input, textarea, select, [contenteditable="true"], [role="dialog"]') !== null
  );
}

export function TopologyView(props: TopologyViewProps) {
  const { t } = useTranslation(['common', 'topology']);
  const format = useFormat();
  const words = useTopologyWords();
  const { graph, map, selection, onSelect, onDirtyChange } = props;
  const root = useRef<HTMLDivElement>(null);

  // Layout of the whole graph (stable under "problems only" and the search).
  const allBundles = useMemo(() => bundleLinks(graph.links), [graph.links]);
  const auto = useMemo(
    () =>
      autoLayout({
        nodes: graph.nodes,
        links: allBundles.map((b) => ({ a: b.a, b: b.b })),
        dependencies: graph.dependencies,
      }),
    [graph.nodes, graph.dependencies, allBundles],
  );
  const merged = useMemo(() => {
    if (map === null || map.layoutMode === 'auto') {
      return { positions: auto.positions, fresh: new Set<string>(), blocks: auto.blocks };
    }
    const m = mergePositions(auto.positions, map.layout);
    return { positions: m.positions, fresh: m.fresh, blocks: [] };
  }, [auto, map]);
  const savedAnnotations = map?.annotations ?? NO_ANNOTATIONS;

  // Edit mode.
  const [session, dispatch] = useReducer(sessionReducer, null);
  const [saving, setSaving] = useState(false);
  const [outcome, setOutcome] = useState<SaveOutcome | null>(null);
  const [invalid, setInvalid] = useState<readonly AnnotationProblem[]>([]);
  const [resetCount, setResetCount] = useState(0);
  const editing = session !== null;
  const doc = session?.state.doc ?? null;
  const positions = doc?.positions ?? merged.positions;
  const annotations = doc?.annotations ?? savedAnnotations;
  const dirty = session !== null && !sameDoc(session.base, session.state.doc);
  useEffect(() => {
    onDirtyChange?.(dirty);
  }, [dirty, onDirtyChange]);
  // Gone (another map is shown in a new screen): nothing unsaved is left behind.
  useEffect(
    () => () => {
      onDirtyChange?.(false);
    },
    [onDirtyChange],
  );

  const startEdit = useCallback(() => {
    setOutcome(null);
    setInvalid([]);
    dispatch({
      type: 'start',
      doc: { mode: 'manual', positions: new Map(merged.positions), annotations: savedAnnotations },
    });
  }, [merged.positions, savedAnnotations]);
  const stopEdit = useCallback(() => {
    dispatch({ type: 'stop' });
    setInvalid([]);
  }, []);
  const change = useCallback((fn: (d: EditorDoc) => EditorDoc, typing?: string) => {
    dispatch(
      typing === undefined
        ? { type: 'change', change: fn }
        : { type: 'change', change: fn, typing },
    );
  }, []);
  const resetAuto = useCallback(() => {
    change((d) => ({ ...d, mode: 'auto', positions: new Map(auto.positions) }));
    setResetCount((n) => n + 1);
  }, [auto.positions, change]);

  const otherMaps = useMemo(
    () => props.maps.filter((m) => m.id !== map?.id),
    [props.maps, map?.id],
  );
  const knownMaps = useMemo(() => new Set(props.maps.map((m) => m.id)), [props.maps]);
  const mapNames = useMemo(
    () => new Map(props.maps.map((m) => [m.id, m.name] as const)),
    [props.maps],
  );

  const save = useCallback(async () => {
    if (session === null || map === null) return;
    const current = session.state.doc;
    const problems = annotationProblems(current.annotations, knownMaps);
    if (problems.length > 0) {
      // Said on the fields; the first one is selected so its field is in front.
      setInvalid(problems);
      setOutcome(null);
      const first = problems.find((p) => p.field !== 'count');
      if (first !== undefined) dispatch({ type: 'select', keys: [first.key], mode: 'replace' });
      return;
    }
    setInvalid([]);
    setSaving(true);
    const request = annotationsRequestOf(current.annotations);
    const result = await props.onSaveLayout({
      layoutMode: current.mode,
      layout: current.mode === 'auto' ? {} : layoutToSave(current.positions),
      version: map.version,
      ...(request === null ? {} : { annotations: request }),
    });
    setSaving(false);
    setOutcome(result);
    if (result === 'saved') {
      dispatch({ type: 'stop' });
    }
  }, [session, map, props, knownMaps]);

  // Where the view is (new annotations are placed in sight).
  const visible = useRef<VisibleArea | null>(null);
  const onVisibleArea = useCallback((area: VisibleArea) => {
    visible.current = area;
  }, []);
  const placeAt = (w: number, h: number): Point => {
    const c = visible.current?.center ?? { x: 400, y: 300 };
    const p = snapToGrid({ x: c.x - w / 2, y: c.y - h / 2 });
    return { x: Math.max(0, p.x), y: Math.max(0, p.y) };
  };
  const add = (kind: AnnotationKind): void => {
    if (doc === null) return;
    const id = newAnnotationId(kind, doc.annotations);
    const n = countOf(doc.annotations, kind) + 1;
    change((d) => {
      const a = d.annotations;
      if (kind === 'area') {
        const at = placeAt(NEW_AREA.w, NEW_AREA.h);
        const name = untrusted(t('topology:topologyEditor.area.defaultName', { n }));
        return {
          ...d,
          annotations: {
            ...a,
            areas: [...a.areas, { id, ...at, ...NEW_AREA, name, color: 'blue' }],
          },
        };
      }
      if (kind === 'note') {
        const at = placeAt(160, 60);
        const text = untrusted(t('topology:topologyEditor.note.defaultText'));
        return { ...d, annotations: { ...a, notes: [...a.notes, { id, ...at, text }] } };
      }
      const at = snapToGrid(visible.current?.center ?? { x: 400, y: 300 });
      const mapId = otherMaps[0]?.id ?? '';
      return {
        ...d,
        annotations: {
          ...a,
          submaps: [...a.submaps, { id, x: Math.max(0, at.x), y: Math.max(0, at.y), mapId }],
        },
      };
    });
    dispatch({ type: 'select', keys: [annotationKey(kind, id)], mode: 'replace' });
    onSelect(null);
  };
  const deleteSelected = useCallback(() => {
    if (session === null) return;
    const keys = new Set([...session.state.selection].filter((k) => !k.startsWith('node:')));
    if (keys.size === 0) return;
    change((d) => withoutAnnotations(d, keys));
  }, [session, change]);

  // What is drawn.
  const shown = useMemo(
    () => (props.problems && !editing ? problemsOnly(graph) : graph),
    [graph, props.problems, editing],
  );
  const bundles = useMemo(() => bundleLinks(shown.links), [shown.links]);
  const allBundleMap = useMemo(() => new Map(allBundles.map((b) => [b.key, b])), [allBundles]);
  const nodeMap = useMemo(() => new Map(graph.nodes.map((n) => [n.id, n])), [graph.nodes]);
  const shownIds = useMemo(() => new Set(shown.nodes.map((n) => n.id)), [shown.nodes]);
  const counts = useMemo(() => graphCounts(graph), [graph]);
  const problemCount = useMemo(
    () =>
      graph.nodes.filter(nodeHasProblem).length +
      graph.links.filter((l) => linkHasProblem(l.state)).length,
    [graph],
  );
  const hasManual = useMemo(() => graph.links.some((l) => l.observed === 'manual'), [graph.links]);

  // The editor as the canvas drives it.
  const canvasEditor: CanvasEditor | null = useMemo(() => {
    if (session === null) return null;
    const current = session.state.doc;
    return {
      selected: session.state.selection,
      onSelectItems: (keys, mode) => {
        dispatch({ type: 'select', keys, mode });
      },
      onDrag: (keys, dx, dy) => {
        dispatch({ type: 'drag', keys, dx, dy });
      },
      onResize: (id, w, h) => {
        dispatch({ type: 'resize', id, w, h });
      },
      onDragEnd: () => {
        dispatch({ type: 'dragEnd' });
      },
      onDragCancel: () => {
        dispatch({ type: 'dragCancel' });
      },
      onNudge: (keys, dx, dy) => {
        dispatch({ type: 'nudge', keys, dx, dy });
      },
      keysIn: (rect) => keysInRect(current, rect, shownIds),
    };
  }, [session, shownIds]);

  // Undo, redo, delete, select all and Esc while editing (not while typing into a field).
  useEffect(() => {
    if (session === null) return undefined;
    const onKey = (event: KeyboardEvent): void => {
      if (inField(event.target) || session.state.dragStart !== null) return;
      const mod = event.ctrlKey || event.metaKey;
      const key = event.key.toLowerCase();
      if (mod && key === 'z' && !event.shiftKey) {
        event.preventDefault();
        dispatch({ type: 'undo' });
      } else if (mod && (key === 'y' || (key === 'z' && event.shiftKey))) {
        event.preventDefault();
        dispatch({ type: 'redo' });
      } else if (event.key === 'Delete' || event.key === 'Backspace') {
        const target = event.target instanceof Node ? event.target : null;
        if (target !== null && root.current?.contains(target) !== true) return;
        event.preventDefault();
        deleteSelected();
      } else if (mod && key === 'a') {
        const target = event.target instanceof Node ? event.target : null;
        if (target === null || root.current?.contains(target) !== true) return;
        event.preventDefault();
        dispatch({ type: 'select', keys: allKeys(session.state.doc), mode: 'replace' });
      } else if (event.key === 'Escape' && session.state.selection.size > 0) {
        dispatch({ type: 'select', keys: [], mode: 'replace' });
      }
    };
    window.addEventListener('keydown', onKey);
    return () => {
      window.removeEventListener('keydown', onKey);
    };
  }, [session, deleteSelected]);

  // Manual links: picking two devices on the map, then the form.
  const [drawing, setDrawing] = useState<Drawing | null>(null);
  const [manualTarget, setManualTarget] = useState<ManualLinkTarget | null>(null);
  const [manualDone, setManualDone] = useState<'saved' | 'deleted' | null>(null);
  const startDrawing = useCallback((from: TopoNode | null) => {
    setManualDone(null);
    setDrawing({
      a: from === null || from.kind !== 'device' ? null : { id: from.id, name: from.name },
      problem: null,
    });
  }, []);
  useEffect(() => {
    if (drawing === null) return undefined;
    const onKey = (event: KeyboardEvent): void => {
      if (event.key === 'Escape') setDrawing(null);
    };
    window.addEventListener('keydown', onKey);
    return () => {
      window.removeEventListener('keydown', onKey);
    };
  }, [drawing]);
  const pick = (id: string): void => {
    if (drawing === null) return;
    const node = nodeMap.get(id);
    if (node === undefined) return;
    if (node.kind !== 'device') {
      setDrawing({ ...drawing, problem: 'unmanaged' });
      return;
    }
    if (drawing.a === null) {
      setDrawing({ a: { id: node.id, name: node.name }, problem: null });
      return;
    }
    if (drawing.a.id === node.id) {
      setDrawing({ ...drawing, problem: 'same' });
      return;
    }
    setManualTarget({ kind: 'new', a: drawing.a, b: { id: node.id, name: node.name } });
    setDrawing(null);
  };
  const onCanvasSelect = (next: TopoSelection | null): void => {
    if (drawing !== null) {
      if (next?.kind === 'node') pick(next.id);
      return;
    }
    onSelect(next);
  };

  // Impact range of the selected device: at once for a device down or not responding, on request
  // for any other one.
  const selectedNode = selection?.kind === 'node' ? nodeMap.get(selection.id) : undefined;
  const [impactChoice, setImpactChoice] = useState<{ id: string; on: boolean } | null>(null);
  const impactShown =
    selectedNode !== undefined &&
    selectedNode.kind === 'device' &&
    (impactChoice?.id === selectedNode.id ? impactChoice.on : offersImpact(selectedNode.state));
  const impactActive = impactShown && !editing && drawing === null;
  const impactRead = useTopologyImpact(impactActive ? selectedNode.id : null, map?.id ?? null);
  const highlight = useMemo(
    () =>
      impactActive && impactRead?.status === 'ready'
        ? impactHighlight(impactRead.impact, graph.links)
        : null,
    [impactActive, impactRead, graph.links],
  );

  // Search: centre on the best match; Enter opens it, "next" walks the matches.
  const matches = useMemo(() => searchNodes(shown.nodes, props.q), [shown.nodes, props.q]);
  const [matchIndex, setMatchIndex] = useState(0);
  const [focusKey, setFocusKey] = useState(0);
  const current: TopoNode | null =
    matches.length === 0 ? null : (matches[matchIndex % matches.length] ?? null);
  const onQuery = (q: string) => {
    setMatchIndex(0);
    setFocusKey((n) => n + 1);
    props.onQuery(q);
  };
  const nextMatch = () => {
    setMatchIndex((i) => i + 1);
    setFocusKey((n) => n + 1);
  };

  const fitKey = `${map?.id ?? 'all'}|${props.problems ? 'p' : 'a'}|${String(resetCount)}`;
  const selectedBundle: LinkBundle | undefined =
    selection?.kind === 'link' ? allBundleMap.get(selection.key) : undefined;
  const itemSelection = session?.state.selection ?? null;
  const editorPanelOpen =
    session !== null &&
    itemSelection !== null &&
    (itemSelection.size > 1 || [...itemSelection].some((k) => !k.startsWith('node:')));
  const panelOpen =
    !editorPanelOpen &&
    selection !== null &&
    (selection.kind === 'node' ? nodeMap.has(selection.id) : selectedBundle !== undefined);

  const mapOptions = [
    {
      value: ALL_DEVICES,
      label: t('topology:page.allDevices'),
      search: t('topology:page.allDevices').toLowerCase(),
      'data-testid': 'topo-map-option-all',
    },
    ...props.maps.map((m) => ({
      value: m.id,
      label: <SafeText value={m.name} />,
      search: String(m.name).toLowerCase(),
      'data-testid': `topo-map-option-${m.id}`,
    })),
  ];

  const updated = props.updatedAt === null ? null : format.time(props.updatedAt);
  const past = session?.state.past.length ?? 0;
  const future = session?.state.future.length ?? 0;
  const selectedAnnotations = [...(itemSelection ?? [])].filter((k) => !k.startsWith('node:'));

  return (
    <div className="topo-view" data-testid="topo-view" ref={root}>
      <div className="topo-toolbar" role="toolbar" aria-label={t('topology:page.label')}>
        <Select<string>
          ariaLabel={t('topology:page.map')}
          value={map?.id ?? ALL_DEVICES}
          options={mapOptions}
          searchable
          width="md"
          disabled={editing}
          onChange={(value) => {
            props.onMapChange(value === ALL_DEVICES ? null : value);
          }}
          data-testid="topo-map-select"
        />
        <span className="topo-toolbar__search">
          <input
            type="search"
            className="ndm-input"
            value={props.q}
            maxLength={200}
            aria-label={t('topology:page.search')}
            placeholder={t('topology:page.searchPlaceholder')}
            onChange={(event) => {
              onQuery(event.target.value);
            }}
            onKeyDown={(event) => {
              if (event.key === 'Enter' && current !== null) {
                event.preventDefault();
                onSelect({ kind: 'node', id: current.id });
              }
            }}
            data-testid="topo-search"
          />
        </span>
        {props.q.trim() === '' ? null : matches.length === 0 ? (
          <span className="topo-toolbar__meta" role="status" data-testid="topo-search-none">
            {t('topology:page.noMatch')}
          </span>
        ) : (
          <>
            <span className="topo-toolbar__meta" role="status" data-testid="topo-search-count">
              {t('topology:page.match', {
                position: (matchIndex % matches.length) + 1,
                count: matches.length,
              })}
            </span>
            {matches.length > 1 ? (
              <button
                type="button"
                className="control-button"
                onClick={nextMatch}
                data-testid="topo-search-next"
              >
                {t('topology:page.nextMatch')}
              </button>
            ) : null}
          </>
        )}
        <label className="topo-toolbar__check">
          <input
            type="checkbox"
            checked={props.problems}
            disabled={editing}
            onChange={(event) => {
              props.onProblems(event.target.checked);
            }}
            data-testid="topo-problems"
          />{' '}
          {t('topology:page.problemsOnly')}
        </label>
        <span className="topo-toolbar__spacer" />
        <span className="topo-toolbar__meta" data-testid="topo-counts">
          {t('topology:page.counts', { devices: graph.nodes.length, links: graph.links.length })}
          {' · '}
          {problemCount === 0
            ? t('topology:page.noProblems')
            : t('topology:page.problems', { count: problemCount })}
        </span>
        {updated === null ? null : (
          <span className="topo-toolbar__meta" data-testid="topo-updated">
            {t('topology:page.updated', { time: updated })}
          </span>
        )}
        {props.canEdit && !editing && graph.nodes.length > 1 ? (
          <button
            type="button"
            className="control-button"
            aria-pressed={drawing !== null}
            onClick={() => {
              if (drawing === null) startDrawing(null);
              else setDrawing(null);
            }}
            data-testid="topo-link-draw"
          >
            {t('topology:topologyEditor.manual.draw')}
          </button>
        ) : null}
        {editing ? (
          <>
            <button
              type="button"
              className="control-button"
              onClick={resetAuto}
              disabled={saving}
              data-testid="topo-edit-reset"
            >
              {t('topology:edit.resetAuto')}
            </button>
            <button
              type="button"
              className="control-button"
              onClick={() => {
                stopEdit();
                setOutcome(null);
                setResetCount((n) => n + 1);
              }}
              disabled={saving}
              data-testid="topo-edit-cancel"
            >
              {t('topology:edit.cancel')}
            </button>
            <button
              type="button"
              className="control-button control-button--primary"
              onClick={() => {
                void save();
              }}
              disabled={saving}
              data-testid="topo-edit-save"
              data-dirty={dirty ? 'true' : 'false'}
            >
              {t('topology:edit.save')}
            </button>
          </>
        ) : props.canEdit && map !== null ? (
          <button
            type="button"
            className="control-button"
            onClick={() => {
              setDrawing(null);
              startEdit();
            }}
            data-testid="topo-edit"
          >
            {t('topology:edit.start')}
          </button>
        ) : null}
        {props.actions}
      </div>
      {editing ? (
        <div
          className="topo-toolbar topo-editor-tools"
          role="toolbar"
          aria-label={t('topology:topologyEditor.tools.label')}
          data-testid="topo-editor-tools"
        >
          <button
            type="button"
            className="control-button"
            onClick={() => {
              add('area');
            }}
            disabled={countOf(annotations, 'area') >= MAX_ANNOTATIONS}
            data-testid="topo-add-area"
          >
            {t('topology:topologyEditor.tools.addArea')}
          </button>
          <button
            type="button"
            className="control-button"
            onClick={() => {
              add('note');
            }}
            disabled={countOf(annotations, 'note') >= MAX_ANNOTATIONS}
            data-testid="topo-add-note"
          >
            {t('topology:topologyEditor.tools.addNote')}
          </button>
          <button
            type="button"
            className="control-button"
            onClick={() => {
              add('submap');
            }}
            disabled={otherMaps.length === 0 || countOf(annotations, 'submap') >= MAX_ANNOTATIONS}
            aria-describedby={otherMaps.length === 0 ? 'topo-add-submap-why' : undefined}
            data-testid="topo-add-submap"
          >
            {t('topology:topologyEditor.tools.addSubmap')}
          </button>
          {otherMaps.length === 0 ? (
            <span id="topo-add-submap-why" className="topo-toolbar__meta">
              {t('topology:topologyEditor.tools.noOtherMap')}
            </span>
          ) : null}
          <label className="topo-toolbar__check">
            <input
              type="checkbox"
              checked={annotations.utilizationLabels}
              onChange={(event) => {
                const on = event.target.checked;
                change((d) => ({ ...d, annotations: { ...d.annotations, utilizationLabels: on } }));
              }}
              data-testid="topo-util-labels"
            />{' '}
            {t('topology:topologyEditor.tools.utilizationLabels')}
          </label>
          <span className="topo-toolbar__spacer" />
          <span className="topo-toolbar__meta" role="status" data-testid="topo-editor-selected">
            {t('topology:topologyEditor.selection.count', { count: itemSelection?.size ?? 0 })}
          </span>
          <button
            type="button"
            className="control-button"
            onClick={deleteSelected}
            disabled={selectedAnnotations.length === 0}
            data-testid="topo-editor-delete-selected"
          >
            {t('topology:topologyEditor.selection.delete', { count: selectedAnnotations.length })}
          </button>
          <button
            type="button"
            className="control-button"
            aria-keyshortcuts="Control+Z"
            onClick={() => {
              dispatch({ type: 'undo' });
            }}
            disabled={past === 0}
            data-testid="topo-undo"
            data-steps={past}
          >
            {t('topology:topologyEditor.tools.undo')}
          </button>
          <button
            type="button"
            className="control-button"
            aria-keyshortcuts="Control+Y Control+Shift+Z"
            onClick={() => {
              dispatch({ type: 'redo' });
            }}
            disabled={future === 0}
            data-testid="topo-redo"
            data-steps={future}
          >
            {t('topology:topologyEditor.tools.redo')}
          </button>
        </div>
      ) : null}
      {editing ? (
        <Notice tone="info" data-testid="topo-edit-hint">
          {t('topology:edit.hint')} {t('topology:topologyEditor.hint')}
        </Notice>
      ) : null}
      {drawing === null ? null : (
        <Notice
          tone="info"
          live="polite"
          data-testid="topo-draw-hint"
          data-step={drawing.a === null ? '1' : '2'}
          actions={
            <button
              type="button"
              className="control-button"
              onClick={() => {
                setDrawing(null);
              }}
              data-testid="topo-draw-cancel"
            >
              {t('topology:topologyEditor.manual.cancel')}
            </button>
          }
        >
          {drawing.a === null ? (
            t('topology:topologyEditor.manual.pickFirst')
          ) : (
            <>
              {t('topology:topologyEditor.manual.pickSecond')} <SafeText value={drawing.a.name} />
            </>
          )}
          {drawing.problem === null ? null : (
            <span className="topo-draw__problem" role="alert" data-testid="topo-draw-problem">
              {' '}
              {t(`topology:topologyEditor.manual.pick.${drawing.problem}`)}
            </span>
          )}
        </Notice>
      )}
      {manualDone === null ? null : (
        <Notice
          tone="success"
          live="polite"
          data-testid="topo-manual-done"
          onDismiss={() => {
            setManualDone(null);
          }}
        >
          <span data-kind={manualDone}>
            {t(`topology:topologyEditor.manual.done.${manualDone}`)}
          </span>
        </Notice>
      )}
      {invalid.length > 0 ? (
        <Notice tone="error" live="assertive" data-testid="topo-edit-invalid">
          {t('topology:topologyEditor.invalid', { count: invalid.length })}
        </Notice>
      ) : null}
      {outcome === 'saved' ? (
        <Notice tone="success" live="polite" data-testid="topo-edit-saved">
          {t('topology:edit.saved')}
        </Notice>
      ) : outcome === 'conflict' ? (
        <Notice
          tone="error"
          live="assertive"
          data-testid="topo-edit-conflict"
          actions={
            <button
              type="button"
              className="control-button"
              onClick={() => {
                stopEdit();
                setOutcome(null);
                props.onReload();
              }}
              data-testid="topo-edit-reload"
            >
              {t('topology:edit.reload')}
            </button>
          }
        >
          {t('topology:edit.conflict')}
        </Notice>
      ) : outcome === 'failed' ? (
        <Notice tone="error" live="assertive" data-testid="topo-edit-failed">
          {t('topology:edit.failed')}
        </Notice>
      ) : outcome === 'invalid' ? (
        <Notice tone="error" live="assertive" data-testid="topo-edit-refused">
          {t('topology:topologyEditor.refused')}
        </Notice>
      ) : null}
      {graph.hiddenDevices > 0 ? (
        <Notice tone="muted" data-testid="topo-hidden">
          {t('topology:page.hidden', { count: graph.hiddenDevices })}
        </Notice>
      ) : null}
      {graph.truncated ? (
        <Notice tone="warn" data-testid="topo-truncated">
          {t('topology:page.truncated')}
        </Notice>
      ) : null}
      {graph.nodes.length === 0 ? (
        <EmptyState
          title={t('topology:page.empty.title')}
          description={t('topology:page.empty.description')}
          data-testid="topo-empty"
        />
      ) : (
        <div className={`topo-body${panelOpen || editorPanelOpen ? ' topo-body--panel' : ''}`}>
          <section className="topo-card topo-card--canvas" aria-label={t('topology:page.label')}>
            {props.refreshFailed ? (
              <p className="topo-stale" role="status" data-testid="topo-stale">
                <span aria-hidden="true">!</span>{' '}
                {t('topology:page.stale', { time: updated ?? '—' })}
              </p>
            ) : null}
            <TopologyCanvas
              nodes={shown.nodes}
              bundles={bundles}
              dependencies={shown.dependencies}
              positions={positions}
              blocks={editing || (map !== null && map.layoutMode === 'manual') ? [] : merged.blocks}
              fresh={editing ? undefined : merged.fresh}
              selection={selection}
              onSelect={onCanvasSelect}
              labels="auto"
              editor={canvasEditor}
              fitKey={fitKey}
              focusId={current?.id ?? null}
              focusKey={focusKey}
              label={t('topology:page.label')}
              describeNode={words.describeNode}
              describeBundle={words.describeBundle}
              highlight={highlight}
              annotations={annotations}
              submaps={map?.submaps}
              mapNames={mapNames}
              onOpenSubmap={
                editing
                  ? undefined
                  : (id) => {
                      props.onMapChange(id);
                    }
              }
              utilizationLabels={annotations.utilizationLabels}
              picking={drawing !== null}
              picked={drawing === null || drawing.a === null ? [] : [drawing.a.id]}
              onVisibleArea={onVisibleArea}
              data-testid="topo-canvas"
            />
            <TopologyLegend
              nodeCounts={counts.nodes}
              linkCounts={counts.links}
              showFresh={merged.fresh.size > 0}
              showDependencies={graph.dependencies.length > 0}
              showManual={hasManual}
              showImpact={highlight !== null}
            />
          </section>
          {editorPanelOpen && doc !== null ? (
            <TopologyEditorPanel
              doc={doc}
              selected={itemSelection}
              maps={otherMaps}
              problems={invalid}
              onChange={change}
              onDelete={deleteSelected}
              onClose={() => {
                dispatch({ type: 'select', keys: [], mode: 'replace' });
              }}
            />
          ) : panelOpen ? (
            <TopologyPanel
              selection={selection}
              nodes={nodeMap}
              links={graph.links}
              bundles={allBundleMap}
              linkDetail={props.linkDetail}
              canRegister={props.canRegister}
              onSelect={onSelect}
              canEditLinks={props.canEdit && !editing}
              onDrawLinkFrom={(node) => {
                startDrawing(node);
              }}
              onEditManualLink={(link) => {
                setManualDone(null);
                setManualTarget({ kind: 'edit', link });
              }}
              nodeExtra={
                selectedNode?.kind === 'device' && !editing && drawing === null ? (
                  <TopologyImpactSection
                    node={selectedNode}
                    read={impactActive ? impactRead : null}
                    shown={impactShown}
                    onShow={(on) => {
                      setImpactChoice({ id: selectedNode.id, on });
                    }}
                  />
                ) : null
              }
            />
          ) : null}
        </div>
      )}
      {manualTarget === null ? null : (
        <ManualLinkDialog
          target={manualTarget}
          onClose={() => {
            setManualTarget(null);
          }}
          onDone={(done) => {
            setManualTarget(null);
            setManualDone(done.kind);
            if (done.kind === 'saved') {
              onSelect({ kind: 'link', key: pairKey(done.link.a.device, done.link.b.device) });
            }
          }}
        />
      )}
    </div>
  );
}

/** The bundle a link selection stands for (for the container's link-detail read). */
export function selectedLinkIds(
  selection: TopoSelection | null,
  links: TopoGraph['links'],
): readonly string[] {
  if (selection?.kind !== 'link') return [];
  return bundleLinks(links)
    .filter((b) => b.key === selection.key)
    .flatMap((b) => b.members.map((m) => m.id));
}
