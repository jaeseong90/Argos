// SPDX-License-Identifier: Apache-2.0
//
// Execution plans as one tree for every engine (docs/21 §1 "쿼리 상세: 계획 여러 개·상대 비용",
// §3.1 "실행 계획", §6, ADR-0011 C-306). The collectors keep each engine's own plan document
// (PlanFormat: PostgreSQL EXPLAIN JSON, MySQL EXPLAIN FORMAT=JSON, SQL Server showplan XML, Oracle
// V$SQL_PLAN rows as JSON) with its literals masked by the core; this module reads the four into
// PlanNode trees, so the plan view draws one tree and one node table with:
//   - the operation, its object (table, index) and a category for the icon (scan, index access,
//     join, sort, aggregate, other);
//   - the optimizer's estimated rows and cost, and the node's own cost (its cost minus its
//     children's) as a share of the plan's total: the bar that shows where the plan spends;
//   - the other properties as text (conditions, join type, ...), masked as stored.
// Every string comes from the database and stays Untrusted (SafeText only). A document that does
// not parse gives null: the screen says so and shows the document as text.
import { untrusted, type Untrusted } from '../../../api/untrusted';

import { attr, firstDescendant, parseXml, type XmlElement } from './xmlLite';

/** The plan formats of the collectors (server spi/dbm PlanFormat). */
export type PlanFormat = 'postgresql_json' | 'mysql_json' | 'sqlserver_xml' | 'oracle_rows_json';

/** The icon category of a node. */
export type PlanCategory = 'scan' | 'index' | 'join' | 'sort' | 'aggregate' | 'other';

export interface PlanNode {
  /** Unique within its plan (the path from the root: `0`, `0.1`, ...). */
  readonly id: string;
  readonly operation: Untrusted;
  readonly category: PlanCategory;
  /** The table or view it reads, or null. */
  readonly object: Untrusted | null;
  /** The index it uses, or null. */
  readonly index: Untrusted | null;
  /** The optimizer's cost of the node with its inputs, or null. */
  readonly totalCost: number | null;
  /**
   * The node's own cost when the engine states it (MySQL read + eval cost); otherwise null and the
   * own cost is the total minus the children's totals.
   */
  readonly ownCost: number | null;
  /** Estimated rows the node returns, or null. */
  readonly rows: number | null;
  /** Other properties, in document order (names and values as text). */
  readonly details: readonly (readonly [Untrusted, Untrusted])[];
  readonly children: readonly PlanNode[];
}

export interface PlanView {
  readonly root: PlanNode;
  /** The plan's total cost (the root's), or null when the engine gave none. */
  readonly totalCost: number | null;
  readonly nodeCount: number;
}

/** Largest plan document read (characters); a bigger one is not parsed. */
export const PLAN_DOCUMENT_MAX = 4 * 1024 * 1024;
/** Most nodes read from one plan. */
export const PLAN_NODES_MAX = 5_000;
/** Longest detail value kept (characters); the rest is cut with an ellipsis. */
const DETAIL_VALUE_MAX = 2_000;

// ---------------------------------------------------------------------------------------------
// Shared
// ---------------------------------------------------------------------------------------------

function num(value: unknown): number | null {
  if (typeof value === 'number') {
    return Number.isFinite(value) ? value : null;
  }
  if (typeof value === 'string' && value.trim() !== '') {
    const parsed = Number(value);
    return Number.isFinite(parsed) ? parsed : null;
  }
  return null;
}

function text(value: unknown): Untrusted | null {
  if (typeof value === 'string') {
    return value === '' ? null : untrusted(value);
  }
  if (typeof value === 'number' || typeof value === 'boolean') {
    return untrusted(String(value));
  }
  return null;
}

function detailValue(value: unknown): Untrusted | null {
  let out: string | null = null;
  if (typeof value === 'string') {
    out = value;
  } else if (typeof value === 'number' || typeof value === 'boolean') {
    out = String(value);
  } else if (Array.isArray(value) && value.every((v) => typeof v !== 'object' || v === null)) {
    out = value.map((v) => String(v)).join(', ');
  }
  if (out === null || out === '') {
    return null;
  }
  return untrusted(out.length > DETAIL_VALUE_MAX ? `${out.slice(0, DETAIL_VALUE_MAX)}…` : out);
}

function isRecord(value: unknown): value is Record<string, unknown> {
  return typeof value === 'object' && value !== null && !Array.isArray(value);
}

/** The category of an operation name (any engine's spelling). */
export function categoryOf(operation: string, options = ''): PlanCategory {
  const op = `${operation} ${options}`.toLowerCase();
  if (/aggregate|group by|groupagg|hashagg|window|grouping|stream aggregate/.test(op)) {
    return 'aggregate';
  }
  if (/join|nested loop|hash match|merge|semi|anti/.test(op)) {
    return 'join';
  }
  if (/sort|order by|top-n|filesort/.test(op)) {
    return 'sort';
  }
  if (/index|seek|rowid|key lookup|rid lookup|bitmap/.test(op)) {
    return /full scan|fast full|index scan|clustered index scan/.test(op) &&
      !/seek|range|unique|rowid/.test(op)
      ? 'scan'
      : 'index';
  }
  if (/scan|table access|full|seq|all\b/.test(op)) {
    return 'scan';
  }
  return 'other';
}

interface Budget {
  left: number;
}

// ---------------------------------------------------------------------------------------------
// PostgreSQL: EXPLAIN (FORMAT JSON) → [{"Plan": {...}}]
// ---------------------------------------------------------------------------------------------

const PG_SKIP = new Set([
  'Node Type',
  'Plans',
  'Relation Name',
  'Index Name',
  'Total Cost',
  'Plan Rows',
  'Parent Relationship',
  'Parallel Aware',
  'Async Capable',
]);

/** PostgreSQL node types: an index scan reads through its index condition (index access). */
function pgCategory(type: string): PlanCategory {
  if (type === 'Seq Scan' || type === 'Parallel Seq Scan' || type === 'Tid Scan') {
    return 'scan';
  }
  if (type.includes('Index') || type === 'Bitmap Heap Scan') {
    return 'index';
  }
  if (
    type === 'Aggregate' ||
    type === 'WindowAgg' ||
    type === 'Group' ||
    type === 'GroupAggregate'
  ) {
    return 'aggregate';
  }
  if (type.includes('Join') || type === 'Nested Loop') {
    return 'join';
  }
  if (type.includes('Sort')) {
    return 'sort';
  }
  return type.endsWith('Scan') ? 'scan' : 'other';
}

function pgNode(raw: Record<string, unknown>, id: string, budget: Budget): PlanNode | null {
  if (budget.left <= 0) {
    return null;
  }
  budget.left -= 1;
  const type = typeof raw['Node Type'] === 'string' ? raw['Node Type'] : 'Unknown';
  const joinType = typeof raw['Join Type'] === 'string' ? raw['Join Type'] : '';
  const strategy = typeof raw.Strategy === 'string' ? raw.Strategy : '';
  const operation = [type, type === 'Aggregate' && strategy !== '' ? `(${strategy})` : '']
    .filter((p) => p !== '')
    .join(' ');
  const children: PlanNode[] = [];
  const plans = Array.isArray(raw.Plans) ? raw.Plans : [];
  plans.forEach((child, i) => {
    if (isRecord(child)) {
      const node = pgNode(child, `${id}.${String(i)}`, budget);
      if (node !== null) {
        children.push(node);
      }
    }
  });
  const details: [Untrusted, Untrusted][] = [];
  for (const [name, value] of Object.entries(raw)) {
    if (PG_SKIP.has(name)) {
      continue;
    }
    const v = detailValue(value);
    if (v !== null) {
      details.push([untrusted(name), v]);
    }
  }
  return {
    id,
    operation: untrusted(
      joinType !== '' && (type.includes('Join') || type === 'Nested Loop')
        ? `${type} (${joinType})`
        : operation,
    ),
    category: pgCategory(type),
    object: text(raw['Relation Name']) ?? text(raw['CTE Name']) ?? text(raw['Function Name']),
    index: text(raw['Index Name']),
    totalCost: num(raw['Total Cost']),
    ownCost: null,
    rows: num(raw['Plan Rows']),
    details,
    children,
  };
}

function parsePostgres(doc: unknown, budget: Budget): PlanNode | null {
  const top: unknown = Array.isArray(doc) ? doc[0] : doc;
  if (!isRecord(top)) {
    return null;
  }
  const plan = isRecord(top.Plan) ? top.Plan : top['Node Type'] !== undefined ? top : null;
  return plan === null ? null : pgNode(plan, '0', budget);
}

// ---------------------------------------------------------------------------------------------
// MySQL: EXPLAIN FORMAT=JSON (format version 1: query_block; version 2: operation/inputs)
// ---------------------------------------------------------------------------------------------

const MYSQL_WRAPPERS: readonly (readonly [string, string])[] = [
  ['ordering_operation', 'Sort'],
  ['grouping_operation', 'Group'],
  ['duplicates_removal', 'Remove duplicates'],
  ['windowing', 'Window'],
  ['buffer_result', 'Buffer result'],
  ['materialized_from_subquery', 'Materialize subquery'],
  ['union_result', 'Union'],
];

const MYSQL_TABLE_SKIP = new Set([
  'table_name',
  'access_type',
  'key',
  'cost_info',
  'rows_produced_per_join',
  'materialized_from_subquery',
  'nested_loop',
]);

function mysqlTable(raw: Record<string, unknown>, id: string, budget: Budget): PlanNode | null {
  if (budget.left <= 0) {
    return null;
  }
  budget.left -= 1;
  const access = typeof raw.access_type === 'string' ? raw.access_type : '';
  const cost = isRecord(raw.cost_info) ? raw.cost_info : {};
  const read = num(cost.read_cost);
  const evalCost = num(cost.eval_cost);
  const own = read === null && evalCost === null ? null : (read ?? 0) + (evalCost ?? 0);
  const details: [Untrusted, Untrusted][] = [];
  for (const [name, value] of Object.entries(raw)) {
    if (MYSQL_TABLE_SKIP.has(name)) {
      continue;
    }
    const v = detailValue(value);
    if (v !== null) {
      details.push([untrusted(name), v]);
    }
  }
  const children: PlanNode[] = [];
  if (isRecord(raw.materialized_from_subquery)) {
    const sub = mysqlBlock(raw.materialized_from_subquery, `${id}.0`, budget, 'Materialize');
    if (sub !== null) {
      children.push(sub);
    }
  }
  const accessName =
    access === 'ALL'
      ? 'Table scan'
      : access === 'index'
        ? 'Index scan'
        : access === ''
          ? 'Table'
          : `Index access (${access})`;
  return {
    id,
    operation: untrusted(accessName),
    category: access === 'ALL' || access === 'index' ? 'scan' : access === '' ? 'other' : 'index',
    object: text(raw.table_name),
    index: text(raw.key),
    totalCost: num(cost.prefix_cost),
    ownCost: own,
    rows: num(raw.rows_produced_per_join) ?? num(raw.rows_examined_per_scan),
    details,
    children,
  };
}

/** A query block or one of its wrapper operations (sort, group, nested loop, union). */
function mysqlBlock(
  raw: Record<string, unknown>,
  id: string,
  budget: Budget,
  name: string,
): PlanNode | null {
  if (budget.left <= 0) {
    return null;
  }
  budget.left -= 1;
  const children: PlanNode[] = [];
  const add = (node: PlanNode | null): void => {
    if (node !== null) {
      children.push(node);
    }
  };
  const next = (): string => `${id}.${String(children.length)}`;
  if (isRecord(raw.query_block)) {
    add(mysqlBlock(raw.query_block, next(), budget, 'Query block'));
  }
  for (const [key, label] of MYSQL_WRAPPERS) {
    const value = raw[key];
    if (isRecord(value)) {
      add(mysqlBlock(value, next(), budget, label));
    }
  }
  if (Array.isArray(raw.nested_loop)) {
    const loop: PlanNode[] = [];
    const loopId = next();
    raw.nested_loop.forEach((entry, i) => {
      if (isRecord(entry) && isRecord(entry.table)) {
        const node = mysqlTable(entry.table, `${loopId}.${String(i)}`, budget);
        if (node !== null) {
          loop.push(node);
        }
      }
    });
    if (budget.left > 0) {
      budget.left -= 1;
      children.push({
        id: loopId,
        operation: untrusted('Nested loop'),
        category: 'join',
        object: null,
        index: null,
        totalCost: loop.reduce<number | null>((max, n) => {
          const c = n.totalCost;
          return c === null ? max : max === null ? c : Math.max(max, c);
        }, null),
        ownCost: 0,
        rows: loop.at(-1)?.rows ?? null,
        details: [],
        children: loop,
      });
    }
  }
  if (isRecord(raw.table)) {
    add(mysqlTable(raw.table, next(), budget));
  }
  if (isRecord(raw.union_result) && Array.isArray(raw.union_result.query_specifications)) {
    raw.union_result.query_specifications.forEach((spec) => {
      if (isRecord(spec)) {
        add(mysqlBlock(spec, next(), budget, 'Query block'));
      }
    });
  }
  const cost = isRecord(raw.cost_info) ? raw.cost_info : {};
  const details: [Untrusted, Untrusted][] = [];
  for (const flag of ['using_filesort', 'using_temporary_table', 'select_id', 'message']) {
    const v = detailValue(raw[flag]);
    if (v !== null) {
      details.push([untrusted(flag), v]);
    }
  }
  const sortCost = num(cost.sort_cost);
  const childTotal = children.reduce((sum, n) => sum + (n.totalCost ?? 0), 0);
  const total = num(cost.query_cost) ?? (children.length > 0 ? childTotal : null);
  const usingFilesort = raw.using_filesort === true;
  return {
    id,
    operation: untrusted(usingFilesort && name === 'Sort' ? 'Sort (filesort)' : name),
    category:
      name === 'Sort'
        ? 'sort'
        : name === 'Group' || name === 'Window'
          ? 'aggregate'
          : name === 'Union'
            ? 'join'
            : 'other',
    object: null,
    index: null,
    totalCost: total,
    ownCost: sortCost,
    rows: null,
    details,
    children,
  };
}

/** MySQL 8.3+ JSON format version 2 (explain_json_format_version=2): operation/inputs. */
function mysqlV2(raw: Record<string, unknown>, id: string, budget: Budget): PlanNode | null {
  if (budget.left <= 0) {
    return null;
  }
  budget.left -= 1;
  const operation = typeof raw.operation === 'string' ? raw.operation : 'Operation';
  const access = typeof raw.access_type === 'string' ? raw.access_type : '';
  const children: PlanNode[] = [];
  const inputs = Array.isArray(raw.inputs) ? raw.inputs : [];
  inputs.forEach((child, i) => {
    if (isRecord(child)) {
      const node = mysqlV2(child, `${id}.${String(i)}`, budget);
      if (node !== null) {
        children.push(node);
      }
    }
  });
  const details: [Untrusted, Untrusted][] = [];
  for (const [name, value] of Object.entries(raw)) {
    if (
      [
        'operation',
        'inputs',
        'table_name',
        'index_name',
        'estimated_total_cost',
        'estimated_rows',
      ].includes(name)
    ) {
      continue;
    }
    const v = detailValue(value);
    if (v !== null) {
      details.push([untrusted(name), v]);
    }
  }
  return {
    id,
    operation: untrusted(operation),
    category: access === 'table' ? 'scan' : access === 'index' ? 'index' : categoryOf(operation),
    object: text(raw.table_name),
    index: text(raw.index_name),
    totalCost: num(raw.estimated_total_cost),
    ownCost: null,
    rows: num(raw.estimated_rows),
    details,
    children,
  };
}

function parseMysql(doc: unknown, budget: Budget): PlanNode | null {
  if (!isRecord(doc)) {
    return null;
  }
  if (isRecord(doc.query_block)) {
    return mysqlBlock(doc.query_block, '0', budget, 'Query block');
  }
  if (typeof doc.operation === 'string') {
    return mysqlV2(doc, '0', budget);
  }
  return null;
}

// ---------------------------------------------------------------------------------------------
// SQL Server: showplan XML (RelOp elements nested under their operator elements)
// ---------------------------------------------------------------------------------------------

const SQLSERVER_DETAIL_ATTRIBUTES = [
  'LogicalOp',
  'EstimateIO',
  'EstimateCPU',
  'EstimateRebinds',
  'EstimateRewinds',
  'Parallel',
  'EstimatedExecutionMode',
  'AvgRowSize',
];

function childRelOps(element: XmlElement): XmlElement[] {
  // The RelOp elements whose nearest RelOp ancestor is `element`.
  const out: XmlElement[] = [];
  const walk = (parent: XmlElement): void => {
    for (const child of parent.children) {
      if (child.localName === 'RelOp') {
        out.push(child);
      } else {
        walk(child);
      }
    }
  };
  walk(element);
  return out;
}

/** The first Object element of an operator itself (not of a nested RelOp). */
function operatorObject(parent: XmlElement): XmlElement | null {
  for (const child of parent.children) {
    if (child.localName === 'RelOp') {
      continue;
    }
    if (child.localName === 'Object') {
      return child;
    }
    const found = operatorObject(child);
    if (found !== null) {
      return found;
    }
  }
  return null;
}

const SQLSERVER_PREDICATES = new Set(['Predicate', 'SeekPredicates', 'SeekPredicateNew']);

function sqlServerNode(element: XmlElement, id: string, budget: Budget): PlanNode | null {
  if (budget.left <= 0) {
    return null;
  }
  budget.left -= 1;
  const physical = attr(element, 'PhysicalOp') ?? 'Operator';
  const logical = attr(element, 'LogicalOp') ?? '';
  const object = operatorObject(element);
  const table = attr(object, 'Table');
  const schema = attr(object, 'Schema');
  const index = attr(object, 'Index');
  const details: [Untrusted, Untrusted][] = [];
  for (const name of SQLSERVER_DETAIL_ATTRIBUTES) {
    const value = attr(element, name);
    if (value !== null && value !== '' && !(name === 'LogicalOp' && value === physical)) {
      details.push([untrusted(name), untrusted(value)]);
    }
  }
  // Predicates as the scalar operator text (masked by the core).
  for (const child of element.children) {
    for (const predicate of child.children) {
      if (SQLSERVER_PREDICATES.has(predicate.localName)) {
        const op = firstDescendant(predicate, 'ScalarOperator');
        const v = attr(op, 'ScalarString');
        if (v !== null && v !== '') {
          details.push([untrusted(predicate.localName), detailValue(v) ?? untrusted('')]);
        }
      }
    }
  }
  const children: PlanNode[] = [];
  childRelOps(element).forEach((child, i) => {
    const node = sqlServerNode(child, `${id}.${String(i)}`, budget);
    if (node !== null) {
      children.push(node);
    }
  });
  return {
    id,
    operation: untrusted(physical),
    category: categoryOf(physical, logical),
    object: table === null ? null : untrusted(schema === null ? table : `${schema}.${table}`),
    index: index === null ? null : untrusted(index),
    totalCost: num(attr(element, 'EstimatedTotalSubtreeCost')),
    ownCost: null,
    rows: num(attr(element, 'EstimateRows')),
    details,
    children,
  };
}

function parseSqlServer(doc: string, budget: Budget): PlanNode | null {
  // A plain element tree (xmlLite): no DOM, nothing reaches the page but text.
  const xml = parseXml(doc);
  if (xml === null) {
    return null;
  }
  const plan = xml.localName === 'QueryPlan' ? xml : firstDescendant(xml, 'QueryPlan');
  if (plan === null) {
    return null;
  }
  const top = childRelOps(plan);
  const first = top[0];
  if (first === undefined) {
    return null;
  }
  if (top.length === 1) {
    return sqlServerNode(first, '0', budget);
  }
  const children = top
    .map((element, i) => sqlServerNode(element, `0.${String(i)}`, budget))
    .filter((node): node is PlanNode => node !== null);
  return {
    id: '0',
    operation: untrusted('Statement'),
    category: 'other',
    object: null,
    index: null,
    totalCost: children.reduce((sum, n) => sum + (n.totalCost ?? 0), 0),
    ownCost: 0,
    rows: null,
    details: [],
    children,
  };
}

// ---------------------------------------------------------------------------------------------
// Oracle: V$SQL_PLAN rows as a JSON array (ID, PARENT_ID, OPERATION, OPTIONS, OBJECT_NAME, ...)
// ---------------------------------------------------------------------------------------------

/** A string or number field as text, else null. */
function scalarText(value: unknown): string | null {
  if (typeof value === 'string') {
    return value;
  }
  return typeof value === 'number' && Number.isFinite(value) ? String(value) : null;
}

function field(row: Record<string, unknown>, name: string): unknown {
  return row[name] ?? row[name.toLowerCase()];
}

const ORACLE_DETAIL = [
  'ACCESS_PREDICATES',
  'FILTER_PREDICATES',
  'BYTES',
  'CPU_COST',
  'IO_COST',
  'TIME',
  'PARTITION_START',
  'PARTITION_STOP',
  'DISTRIBUTION',
];

function parseOracle(doc: unknown, budget: Budget): PlanNode | null {
  const rows = Array.isArray(doc)
    ? doc
    : isRecord(doc) && Array.isArray(doc.rows)
      ? doc.rows
      : null;
  if (rows === null) {
    return null;
  }
  interface Row {
    id: number;
    parent: number | null;
    raw: Record<string, unknown>;
  }
  const list: Row[] = [];
  for (const raw of rows) {
    if (!isRecord(raw)) {
      continue;
    }
    const id = num(field(raw, 'ID'));
    if (id === null) {
      continue;
    }
    list.push({ id, parent: num(field(raw, 'PARENT_ID')), raw });
  }
  if (list.length === 0) {
    return null;
  }
  const childrenOf = new Map<number | null, Row[]>();
  for (const row of list) {
    const key = list.some((r) => r.id === row.parent) ? row.parent : null;
    const siblings = childrenOf.get(key) ?? [];
    siblings.push(row);
    childrenOf.set(key, siblings);
  }
  const build = (row: Row, id: string, seen: Set<number>): PlanNode | null => {
    if (budget.left <= 0 || seen.has(row.id)) {
      return null;
    }
    budget.left -= 1;
    seen.add(row.id);
    const operation = scalarText(field(row.raw, 'OPERATION')) ?? 'OPERATION';
    const options = scalarText(field(row.raw, 'OPTIONS')) ?? '';
    const owner = field(row.raw, 'OBJECT_OWNER');
    const name = field(row.raw, 'OBJECT_NAME');
    const objectType = scalarText(field(row.raw, 'OBJECT_TYPE')) ?? '';
    const isIndex = operation === 'INDEX' || objectType.startsWith('INDEX');
    const objectName =
      typeof name === 'string' && name !== ''
        ? typeof owner === 'string' && owner !== ''
          ? `${owner}.${name}`
          : name
        : null;
    const details: [Untrusted, Untrusted][] = [];
    for (const key of ORACLE_DETAIL) {
      const v = detailValue(field(row.raw, key));
      if (v !== null) {
        details.push([untrusted(key), v]);
      }
    }
    const kids = (childrenOf.get(row.id) ?? [])
      .slice()
      .sort(
        (a, b) => (num(field(a.raw, 'POSITION')) ?? a.id) - (num(field(b.raw, 'POSITION')) ?? b.id),
      );
    const children: PlanNode[] = [];
    kids.forEach((kid, i) => {
      const node = build(kid, `${id}.${String(i)}`, seen);
      if (node !== null) {
        children.push(node);
      }
    });
    return {
      id,
      operation: untrusted(options === '' ? operation : `${operation} ${options}`),
      category: categoryOf(operation, options),
      object: isIndex || objectName === null ? null : untrusted(objectName),
      index: isIndex && objectName !== null ? untrusted(objectName) : null,
      totalCost: num(field(row.raw, 'COST')),
      ownCost: null,
      rows: num(field(row.raw, 'CARDINALITY')),
      details,
      children,
    };
  };
  const roots = (childrenOf.get(null) ?? []).sort((a, b) => a.id - b.id);
  const first = roots[0];
  if (first === undefined) {
    return null;
  }
  return build(first, '0', new Set());
}

// ---------------------------------------------------------------------------------------------
// Entry points
// ---------------------------------------------------------------------------------------------

function countNodes(root: PlanNode): number {
  let count = 0;
  const stack: PlanNode[] = [root];
  while (stack.length > 0) {
    const node = stack.pop();
    if (node === undefined) {
      break;
    }
    count += 1;
    stack.push(...node.children);
  }
  return count;
}

/** The plan tree of a stored plan document, or null when it cannot be read. */
export function parsePlan(format: string, document: string): PlanView | null {
  if (document.length === 0 || document.length > PLAN_DOCUMENT_MAX) {
    return null;
  }
  const budget: Budget = { left: PLAN_NODES_MAX };
  let root: PlanNode | null;
  try {
    switch (format.toLowerCase()) {
      case 'postgresql_json':
        root = parsePostgres(JSON.parse(document), budget);
        break;
      case 'mysql_json':
        root = parseMysql(JSON.parse(document), budget);
        break;
      case 'sqlserver_xml':
        root = parseSqlServer(document, budget);
        break;
      case 'oracle_rows_json':
        root = parseOracle(JSON.parse(document), budget);
        break;
      default:
        root = null;
    }
  } catch {
    root = null;
  }
  if (root === null) {
    return null;
  }
  return { root, totalCost: root.totalCost, nodeCount: countNodes(root) };
}

/** The own cost of each node (its stated own cost, else its cost minus its inputs', ≥ 0). */
export function ownCosts(root: PlanNode): Map<string, number | null> {
  const out = new Map<string, number | null>();
  const stack: PlanNode[] = [root];
  while (stack.length > 0) {
    const node = stack.pop();
    if (node === undefined) {
      break;
    }
    if (node.ownCost !== null) {
      out.set(node.id, Math.max(0, node.ownCost));
    } else if (node.totalCost === null) {
      out.set(node.id, null);
    } else {
      const inputs = node.children.reduce((sum, child) => sum + (child.totalCost ?? 0), 0);
      out.set(node.id, Math.max(0, node.totalCost - inputs));
    }
    stack.push(...node.children);
  }
  return out;
}

/**
 * The share of the plan's cost each node spends itself (0..1): its own cost over the sum of all
 * own costs, so the bars add up to the whole plan even where an engine's cumulative costs do not
 * (MySQL prefix costs, nested loops). Null for a node without a cost.
 */
export function costShares(root: PlanNode): Map<string, number | null> {
  const own = ownCosts(root);
  let sum = 0;
  for (const value of own.values()) {
    if (value !== null) {
      sum += value;
    }
  }
  const out = new Map<string, number | null>();
  for (const [id, value] of own) {
    out.set(id, value === null || !(sum > 0) ? null : value / sum);
  }
  return out;
}

/** One row of the plan's node table. */
export interface PlanRow {
  readonly node: PlanNode;
  readonly depth: number;
  readonly hasChildren: boolean;
  /** The node is the last of its siblings (for the tree guides). */
  readonly last: boolean;
}

/** The nodes in display order (depth first), skipping the children of collapsed nodes. */
export function planRows(root: PlanNode, collapsed: ReadonlySet<string> = new Set()): PlanRow[] {
  const out: PlanRow[] = [];
  const stack: { node: PlanNode; depth: number; last: boolean }[] = [
    { node: root, depth: 0, last: true },
  ];
  while (stack.length > 0) {
    const item = stack.pop();
    if (item === undefined) {
      break;
    }
    const { node, depth, last } = item;
    out.push({ node, depth, hasChildren: node.children.length > 0, last });
    if (!collapsed.has(node.id)) {
      for (let i = node.children.length - 1; i >= 0; i -= 1) {
        const child = node.children[i];
        if (child !== undefined) {
          stack.push({ node: child, depth: depth + 1, last: i === node.children.length - 1 });
        }
      }
    }
  }
  return out;
}

/** The node with the largest own cost (the plan's most expensive step), or null. */
export function costliestNode(root: PlanNode): PlanNode | null {
  const shares = costShares(root);
  let best: PlanNode | null = null;
  let bestShare = -1;
  const stack: PlanNode[] = [root];
  while (stack.length > 0) {
    const node = stack.pop();
    if (node === undefined) {
      break;
    }
    const share = shares.get(node.id) ?? null;
    if (share !== null && share > bestShare) {
      best = node;
      bestShare = share;
    }
    stack.push(...node.children);
  }
  return best;
}

/** One node row of the server's plan answer (DbmNode): the flat form of a stored plan. */
export interface PlanNodeRow {
  readonly id: number;
  readonly parent_id: number | null;
  readonly operation: Untrusted;
  readonly object: Untrusted | null;
  readonly index: Untrusted | null;
  readonly detail: Untrusted | null;
  readonly estimated_rows: number | null;
  readonly total_cost: number | null;
}

/**
 * The plan tree of the server's node rows, for a document the screen cannot read itself (an
 * engine form it does not know, a document over the size limit). The first row without a parent is
 * the root; other parentless rows and rows of a parent cycle hang under it, so no row is lost and
 * the tree stays a tree. The format names the engine, so that operation names read as that engine
 * means them (a PostgreSQL "Index Scan" reads through its index; a SQL Server one reads all of it).
 * Null when there are no rows.
 */
export function planFromNodes(rows: readonly PlanNodeRow[], format = ''): PlanView | null {
  const postgres = format.toLowerCase() === 'postgresql_json';
  const byId = new Map<number, PlanNodeRow>();
  for (const row of rows.slice(0, PLAN_NODES_MAX)) {
    if (!byId.has(row.id)) {
      byId.set(row.id, row);
    }
  }
  const children = new Map<number, PlanNodeRow[]>();
  const roots: PlanNodeRow[] = [];
  for (const row of byId.values()) {
    const parent = row.parent_id;
    if (parent === null || parent === row.id || !byId.has(parent)) {
      roots.push(row);
    } else {
      const list = children.get(parent) ?? [];
      list.push(row);
      children.set(parent, list);
    }
  }
  const primary = roots[0] ?? [...byId.values()][0];
  if (primary === undefined) {
    return null;
  }
  const extra: PlanNodeRow[] = roots.slice(1);
  const kidsOf = (row: PlanNodeRow): readonly PlanNodeRow[] =>
    row === primary ? [...(children.get(row.id) ?? []), ...extra] : (children.get(row.id) ?? []);
  const visited = new Set<number>();
  const order: { row: PlanNodeRow; path: string }[] = [];
  const visit = (start: PlanNodeRow, path: string): void => {
    const stack: { row: PlanNodeRow; path: string }[] = [{ row: start, path }];
    for (let top = stack.pop(); top !== undefined; top = stack.pop()) {
      if (visited.has(top.row.id)) {
        continue;
      }
      visited.add(top.row.id);
      order.push(top);
      const kids = kidsOf(top.row);
      for (let i = kids.length - 1; i >= 0; i -= 1) {
        const kid = kids[i];
        if (kid !== undefined) {
          stack.push({ row: kid, path: `${top.path}.${String(i)}` });
        }
      }
    }
  };
  visit(primary, '0');
  for (const row of byId.values()) {
    if (!visited.has(row.id)) {
      // A parent cycle: no row of it was reachable from a root.
      extra.push(row);
      visit(row, `0.${String(kidsOf(primary).length - 1)}`);
    }
  }
  const built = new Map<number, PlanNode>();
  for (let i = order.length - 1; i >= 0; i -= 1) {
    const entry = order[i];
    if (entry === undefined) {
      continue;
    }
    const { row, path } = entry;
    const kids: PlanNode[] = [];
    for (const kid of kidsOf(row)) {
      const node = built.get(kid.id);
      if (node !== undefined && kid.id !== row.id) {
        kids.push(node);
      }
    }
    built.set(row.id, {
      id: path,
      operation: row.operation,
      category: postgres ? pgCategory(row.operation) : categoryOf(row.operation, row.detail ?? ''),
      object: row.object === '' ? null : row.object,
      index: row.index === '' ? null : row.index,
      totalCost: num(row.total_cost),
      ownCost: null,
      rows: num(row.estimated_rows),
      details: row.detail === null || row.detail === '' ? [] : [[untrusted('detail'), row.detail]],
      children: kids,
    });
  }
  const root = built.get(primary.id);
  return root === undefined
    ? null
    : { root, totalCost: root.totalCost, nodeCount: countNodes(root) };
}
