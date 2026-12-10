// SPDX-License-Identifier: Apache-2.0
//
// The layout CSV of a room (docs/26 4.5, ADR-0011 C-328): one row per rack or structure with the
// columns `type,name,x,y,w,h,facing,u_height,kind,label` (type rack or structure). Export writes
// the draft; import reads a file or a pasted table (comma- or tab-separated, e.g. copied from a
// spreadsheet), checks every row and says why a row is refused, and loads the result into the edit
// session's draft, which one save then sends as one batch. A rack row with the name of a rack of
// the room updates that rack; a structure row updates the structure of the same kind at the same
// cell; any other row creates. With `replace`, objects the file does not name are removed. The
// final layout is checked as a whole (so two racks may swap places in one file). At most 2,000
// rows. This is not the item import (`POST /facility/import`), which mounts devices in racks.
//
// Cells starting with = + - @ are written with a leading apostrophe so a spreadsheet does not run
// them as formulas (SEC-63); import removes that apostrophe again, so a round trip is lossless.
import { untrusted } from '../../../api/untrusted';
import { hasControlCharacter } from '../../../state/urlState';

import {
  problemAt,
  type DraftItem,
  type DraftRack,
  type DraftStructure,
  type RoomDraft,
} from './draft';
import { FACINGS, STRUCTURE_KINDS, overlaps, type Facing, type StructureKind } from './floor';
import { nameProblem } from './naming';
import { U_HEIGHT_DEFAULT, U_HEIGHT_MAX, U_HEIGHT_MIN } from './rack';

export const LAYOUT_COLUMNS = [
  'type',
  'name',
  'x',
  'y',
  'w',
  'h',
  'facing',
  'u_height',
  'kind',
  'label',
] as const;
export type LayoutColumn = (typeof LAYOUT_COLUMNS)[number];

/** Most data rows of one layout file. */
export const LAYOUT_ROWS_MAX = 2_000;
/** Most characters of one layout file or paste. */
export const LAYOUT_TEXT_MAX = 1_000_000;
/** Most characters of a structure label. */
export const LABEL_MAX = 32;

// ---------------------------------------------------------------------------------------------
// Reading CSV and TSV
// ---------------------------------------------------------------------------------------------

/** The rows of a delimited text (RFC 4180 quotes; tab-separated when the first line has a tab). */
export function parseDelimited(text: string): string[][] {
  const body = text.startsWith('\uFEFF') ? text.slice(1) : text;
  const firstLine = body.split(/\r?\n/, 1)[0] ?? '';
  const delimiter = firstLine.includes('\t') ? '\t' : ',';
  const rows: string[][] = [];
  let row: string[] = [];
  let cell = '';
  let quoted = false;
  let i = 0;
  while (i < body.length) {
    const ch = body[i] ?? '';
    if (quoted) {
      if (ch === '"') {
        if (body[i + 1] === '"') {
          cell += '"';
          i += 2;
          continue;
        }
        quoted = false;
      } else {
        cell += ch;
      }
      i += 1;
      continue;
    }
    if (ch === '"' && cell === '') {
      quoted = true;
    } else if (ch === delimiter) {
      row.push(cell);
      cell = '';
    } else if (ch === '\n' || ch === '\r') {
      row.push(cell);
      rows.push(row);
      row = [];
      cell = '';
      if (ch === '\r' && body[i + 1] === '\n') i += 1;
    } else {
      cell += ch;
    }
    i += 1;
  }
  if (cell !== '' || row.length > 0) {
    row.push(cell);
    rows.push(row);
  }
  return rows.filter((r) => r.some((c) => c.trim() !== ''));
}

const FORMULA_START = /^[=+\-@\t\r]/;

/** A cell as written: quoted when needed, a formula-like start behind an apostrophe. */
function cellOut(value: string): string {
  const safe = FORMULA_START.test(value) ? `'${value}` : value;
  return /[",\n\r]|^\s|\s$/.test(safe) ? `"${safe.replace(/"/g, '""')}"` : safe;
}

/** A cell as read: the apostrophe written before a formula-like start removed. */
function cellIn(value: string): string {
  return value.startsWith("'") && FORMULA_START.test(value.slice(1)) ? value.slice(1) : value;
}

// ---------------------------------------------------------------------------------------------
// Export
// ---------------------------------------------------------------------------------------------

/** The layout CSV of a draft: racks by name, then structures by place (UTF-8 BOM for spreadsheets). */
export function exportLayout(draft: RoomDraft): string {
  const racks = draft.items
    .filter((i): i is DraftRack => i.kind === 'rack')
    .sort((a, b) => a.name.localeCompare(b.name, 'en', { numeric: true }));
  const structures = draft.items
    .filter((i): i is DraftStructure => i.kind === 'structure')
    .sort((a, b) => a.y - b.y || a.x - b.x || a.structure.localeCompare(b.structure));
  const lines = [LAYOUT_COLUMNS.join(',')];
  for (const r of racks) {
    lines.push(
      ['rack', r.name, r.x, r.y, r.w, r.h, r.facing, r.uHeight, '', '']
        .map((v) => cellOut(String(v)))
        .join(','),
    );
  }
  for (const s of structures) {
    lines.push(
      ['structure', '', s.x, s.y, s.w, s.h, '', '', s.structure, s.label]
        .map((v) => cellOut(String(v)))
        .join(','),
    );
  }
  return `\uFEFF${lines.join('\r\n')}\r\n`;
}

// ---------------------------------------------------------------------------------------------
// Import
// ---------------------------------------------------------------------------------------------

/** Why a row is refused. */
export type RowReason =
  | 'type'
  | 'columns'
  | 'name'
  | 'nameTooLong'
  | 'nameTilde'
  | 'control'
  | 'duplicate'
  | 'number'
  | 'facing'
  | 'uHeight'
  | 'kind'
  | 'label'
  | 'size'
  | 'outside'
  | 'overlap';

export interface LayoutRow {
  /** The row's line number in the file (the header is line 1 when there is one). */
  readonly line: number;
  readonly type: 'rack' | 'structure' | null;
  /** The rack's name or the structure's kind, for the result table (operator text). */
  readonly title: string;
  readonly action: 'create' | 'update' | 'unchanged' | 'refused';
  readonly reasons: readonly RowReason[];
  /** The draft key of the object the row makes or changes. */
  readonly key: string | null;
}

export interface LayoutImport {
  readonly rows: readonly LayoutRow[];
  /** The draft with every row applied; null when any row is refused. */
  readonly draft: RoomDraft | null;
  readonly counts: {
    readonly create: number;
    readonly update: number;
    readonly unchanged: number;
    readonly remove: number;
    readonly refused: number;
  };
  /** The file's own problem (empty, too many rows, too long), before any row. */
  readonly fileProblem: 'empty' | 'tooManyRows' | 'tooLong' | null;
}

function columnsOf(header: readonly string[]): Map<LayoutColumn, number> | null {
  const names = header.map((h) => h.trim().toLowerCase());
  // A data row holds `rack` or `structure` in its type column, never the word `type`.
  if (!names.includes('type')) return null;
  const map = new Map<LayoutColumn, number>();
  names.forEach((name, index) => {
    if ((LAYOUT_COLUMNS as readonly string[]).includes(name) && !map.has(name as LayoutColumn)) {
      map.set(name as LayoutColumn, index);
    }
  });
  return map;
}

const DEFAULT_COLUMNS = new Map<LayoutColumn, number>(LAYOUT_COLUMNS.map((c, i) => [c, i]));

function intOf(text: string, fallback: number | null): number | null | 'bad' {
  const t = text.trim();
  if (t === '') return fallback;
  if (!/^\d{1,4}$/.test(t)) return 'bad';
  return Number(t);
}

interface Parsed {
  readonly line: number;
  readonly type: 'rack' | 'structure' | null;
  readonly title: string;
  readonly reasons: RowReason[];
  readonly item: DraftItem | null;
}

/**
 * The rows of a layout text checked against a draft and applied to it (see the file comment).
 * Refused rows carry their reasons; the result's draft is null while any row is refused.
 */
export function importLayout(
  text: string,
  draft: RoomDraft,
  options: { readonly replace?: boolean } = {},
): LayoutImport {
  const empty = { create: 0, update: 0, unchanged: 0, remove: 0, refused: 0 };
  if (text.length > LAYOUT_TEXT_MAX) {
    return { rows: [], draft: null, counts: empty, fileProblem: 'tooLong' };
  }
  const table = parseDelimited(text);
  const header = table[0] === undefined ? null : columnsOf(table[0]);
  const data = header === null ? table : table.slice(1);
  const offset = header === null ? 1 : 2;
  if (data.length === 0) return { rows: [], draft: null, counts: empty, fileProblem: 'empty' };
  if (data.length > LAYOUT_ROWS_MAX) {
    return { rows: [], draft: null, counts: empty, fileProblem: 'tooManyRows' };
  }
  const columns = header ?? DEFAULT_COLUMNS;
  const racksByName = new Map<string, DraftRack>();
  const structuresAt = new Map<string, DraftStructure>();
  for (const item of draft.items) {
    if (item.kind === 'rack') racksByName.set(item.name.toLowerCase(), item);
    else structuresAt.set(`${item.structure}@${String(item.x)},${String(item.y)}`, item);
  }
  let nextRef = draft.nextRef;
  const seenNames = new Map<string, number>();
  const usedKeys = new Set<string>();
  const parsed: Parsed[] = data.map((cells, index): Parsed => {
    const line = index + offset;
    const get = (c: LayoutColumn) => cellIn((cells[columns.get(c) ?? -1] ?? '').trim());
    const reasons: RowReason[] = [];
    const type = get('type').toLowerCase();
    if (header === null && cells.length > LAYOUT_COLUMNS.length) reasons.push('columns');
    if (type !== 'rack' && type !== 'structure') {
      return { line, type: null, title: get('name') || get('kind'), reasons: ['type'], item: null };
    }
    // An update keeps what the row leaves empty; a new object needs x and y.
    const name = get('name');
    const lower = name.toLowerCase();
    const existingRack = type === 'rack' ? racksByName.get(lower) : undefined;
    const x = intOf(get('x'), existingRack?.x ?? null);
    const y = intOf(get('y'), existingRack?.y ?? null);
    const w = intOf(get('w'), existingRack?.w ?? 1);
    const h = intOf(get('h'), existingRack?.h ?? 1);
    const nums = [x, y, w, h];
    if (nums.some((n) => n === 'bad' || n === null)) reasons.push('number');
    const at = {
      x: typeof x === 'number' ? x : 0,
      y: typeof y === 'number' ? y : 0,
      w: typeof w === 'number' ? w : 1,
      h: typeof h === 'number' ? h : 1,
    };
    if (type === 'rack') {
      const problem = nameProblem(name, []);
      if (problem === 'required') reasons.push('name');
      if (problem === 'tooLong') reasons.push('nameTooLong');
      if (problem === 'tilde') reasons.push('nameTilde');
      if (problem === 'control') reasons.push('control');
      if (name !== '' && seenNames.has(lower)) reasons.push('duplicate');
      seenNames.set(lower, line);
      const facingText = get('facing').toUpperCase();
      const facing = facingText === '' ? null : facingText;
      if (facing !== null && !(FACINGS as readonly string[]).includes(facing)) {
        reasons.push('facing');
      }
      const u = intOf(get('u_height'), null);
      if (u === 'bad' || (typeof u === 'number' && (u < U_HEIGHT_MIN || u > U_HEIGHT_MAX))) {
        reasons.push('uHeight');
      }
      const existing = existingRack;
      const key = existing !== undefined && !usedKeys.has(existing.key) ? existing.key : null;
      const item: DraftRack = {
        ...(existing ?? {
          kind: 'rack',
          id: null,
          version: null,
          numbering: 'bottom_up',
          notes: untrusted(''),
          health: 'empty',
          down: 0,
          warning: 0,
        }),
        kind: 'rack',
        key: key ?? `n${String(nextRef++)}`,
        name: untrusted(name),
        ...at,
        facing: (facing as Facing | null) ?? existing?.facing ?? 'S',
        uHeight: typeof u === 'number' ? u : (existing?.uHeight ?? U_HEIGHT_DEFAULT),
      };
      if (key !== null) usedKeys.add(key);
      return { line, type: 'rack', title: name, reasons, item };
    }
    const kindText = get('kind').toLowerCase();
    if (!(STRUCTURE_KINDS as readonly string[]).includes(kindText)) reasons.push('kind');
    const kind = kindText as StructureKind;
    const label = get('label');
    if (Array.from(label).length > LABEL_MAX) reasons.push('label');
    if (hasControlCharacter(label)) reasons.push('control');
    const existing = structuresAt.get(`${kind}@${String(at.x)},${String(at.y)}`);
    const key = existing !== undefined && !usedKeys.has(existing.key) ? existing.key : null;
    const item: DraftStructure = {
      kind: 'structure',
      key: key ?? `n${String(nextRef++)}`,
      id: existing?.id ?? null,
      version: existing?.version ?? null,
      structure: kind,
      label: untrusted(label),
      ...at,
    };
    if (key !== null) usedKeys.add(key);
    return { line, type: 'structure', title: kindText, reasons, item };
  });
  // The final layout: the rows' objects plus what the file leaves alone (unless replacing).
  const touched = new Set(parsed.flatMap((p) => (p.item === null ? [] : [p.item.key])));
  const kept = options.replace === true ? [] : draft.items.filter((i) => !touched.has(i.key));
  // A row without a valid place is placed nowhere (it cannot clash with the others).
  const rowItems = parsed.flatMap((p) =>
    p.item === null || p.reasons.includes('number') ? [] : [p.item],
  );
  const keptRackNames = new Set(
    kept.flatMap((i) => (i.kind === 'rack' ? [i.name.toLowerCase()] : [])),
  );
  const finalDraft: RoomDraft = { ...draft, items: [...kept, ...rowItems], nextRef };
  for (const p of parsed) {
    if (p.item === null || p.reasons.includes('number')) continue;
    // Size and grid first (against an empty room), then the other objects of the final layout.
    const problem = problemAt(p.item, { ...finalDraft, items: [] });
    if (problem === 'size' || problem === 'outside') {
      p.reasons.push(problem);
      continue;
    }
    const clash = finalDraft.items.some(
      (other) => other.key !== p.item?.key && p.item !== null && overlaps(p.item, other),
    );
    if (clash) p.reasons.push('overlap');
    if (
      p.item.kind === 'rack' &&
      p.item.id === null &&
      keptRackNames.has(p.item.name.toLowerCase())
    ) {
      p.reasons.push('duplicate');
    }
  }
  const before = new Map(draft.items.map((i) => [i.key, i]));
  const rows = parsed.map((p): LayoutRow => {
    const action: LayoutRow['action'] =
      p.reasons.length > 0 || p.item === null
        ? 'refused'
        : before.has(p.item.key)
          ? sameItem(before.get(p.item.key), p.item)
            ? 'unchanged'
            : 'update'
          : 'create';
    return {
      line: p.line,
      type: p.type,
      title: p.title,
      action,
      reasons: [...new Set(p.reasons)],
      key: p.item?.key ?? null,
    };
  });
  const count = (a: LayoutRow['action']) => rows.filter((r) => r.action === a).length;
  const remove =
    options.replace === true ? draft.items.filter((i) => !touched.has(i.key)).length : 0;
  const refused = count('refused');
  return {
    rows,
    draft: refused > 0 ? null : finalDraft,
    counts: {
      create: count('create'),
      update: count('update'),
      unchanged: count('unchanged'),
      remove,
      refused,
    },
    fileProblem: null,
  };
}

function sameItem(a: DraftItem | undefined, b: DraftItem): boolean {
  if (a === undefined || a.kind !== b.kind) return false;
  if (a.x !== b.x || a.y !== b.y || a.w !== b.w || a.h !== b.h) return false;
  if (a.kind === 'rack' && b.kind === 'rack') {
    return a.name === b.name && a.facing === b.facing && a.uHeight === b.uHeight;
  }
  if (a.kind === 'structure' && b.kind === 'structure') {
    return a.structure === b.structure && a.label === b.label;
  }
  return false;
}
