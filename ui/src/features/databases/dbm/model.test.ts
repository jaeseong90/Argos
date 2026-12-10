// SPDX-License-Identifier: Apache-2.0
//
// T-UI-dbm-1~8 (ADR-0011 C-306): the models of the database monitoring screens (docs/21 §8):
// wait-group load stacking and its summary, the lock-chain forest (chains, several blockers,
// blockers outside the snapshot, cycles, the size bound), the plan trees of the four engine formats
// with their cost shares, the query metric rows (derived values, sort with Other last, engine
// columns, stored procedures), settings against defaults, collection capabilities and setup SQL,
// session counts, filters and sorts, and the list's summary columns and filters.
// Requirements (test/README.md §5): { type: 'req', description: 'C-306' }
import { describe, expect, it } from 'vitest';

import type { DbmSummaryRow } from '../../../api/dbm';
import { untrusted } from '../../../api/untrusted';

import {
  capabilityOf,
  itemKind,
  needsPassword,
  scriptText,
  sortItems,
  stepsFor,
  worstCapability,
  type CollectionItem,
  type InstallScript,
} from './collection';
import { INSTALL_VERSIONS, installVersionOf } from './InstallSqlSection';
import {
  callerApps,
  connectionUsage,
  hasTag,
  loadByGroup,
  loadTotal,
  tagOptions,
} from './listSummary';
import { buildLockForest, flattenForest, type LockKey } from './lockTree';
import { costliestNode, costShares, ownCosts, parsePlan, planRows } from './planTree';
import {
  engineColumnUnit,
  engineColumnValue,
  filterQueryRows,
  groupByProcedure,
  OTHER_SIGNATURE,
  reportedEngineColumns,
  sortQueryRows,
  viewRows,
  type QueryMetricRow,
} from './queryMetrics';
import {
  countSessions,
  filterSessions,
  lockKeyOf,
  parseSessionState,
  sortSessions,
  type ActiveSessionView,
} from './sessions';
import {
  differsFromDefault,
  recentChanges,
  settingCounts,
  visibleSettings,
  type SettingRow,
} from './settings';
import {
  groupShares,
  niceAxis,
  parseWaitGroup,
  stackLoad,
  summarizeLoad,
  waitLoadOf,
} from './waitGroups';
import { attr, firstDescendant, parseXml, XML_DEPTH_MAX, XML_ELEMENTS_MAX } from './xmlLite';

const T0 = Date.parse('2026-12-08T09:00:00Z');
const MIN = 60_000;

describe('T-UI-dbm-1 wait-group load', () => {
  it('T-UI-dbm-1 folds engine group names into the six groups', () => {
    expect(parseWaitGroup('CPU')).toBe('cpu');
    expect(parseWaitGroup('User I/O')).toBe('io');
    expect(parseWaitGroup('Lock')).toBe('lock');
    expect(parseWaitGroup('Concurrency')).toBe('lock');
    expect(parseWaitGroup('commit-log')).toBe('commit_log');
    expect(parseWaitGroup('Network')).toBe('network');
    expect(parseWaitGroup('Idle')).toBe('other');
    expect(parseWaitGroup(null)).toBe('other');
  });

  it('T-UI-dbm-1 adds series of one group, keeps gaps and stacks bottom first', () => {
    const ts = [0, 1, 2].map((i) => new Date(T0 + i * MIN).toISOString());
    const load = waitLoadOf(ts, [
      { group: { wait_group: 'cpu' }, values: [1, 2, null] },
      { group: { wait_group: 'CPU' }, values: [0.5, null, null] },
      { group: { wait_group: 'lock' }, values: [2, 0, null] },
      { group: { wait_group: 'io' }, values: [-1, 1, null] },
    ]);
    expect(load.groups.cpu).toEqual([1.5, 2, null]);
    expect(load.groups.lock).toEqual([2, 0, null]);
    // A negative value is clamped to zero.
    expect(load.groups.io).toEqual([0, 1, null]);
    const columns = stackLoad(load);
    expect(columns[0]?.total).toBe(3.5);
    expect(columns[0]?.parts.map((p) => [p.group, p.y0, p.y1])).toEqual([
      ['cpu', 0, 1.5],
      ['lock', 1.5, 3.5],
    ]);
    // The third step has no value in any group: a gap, not a zero.
    expect(columns[2]?.total).toBeNull();
    const summary = summarizeLoad(load);
    expect(summary.stepsWithData).toBe(2);
    expect(summary.steps).toBe(3);
    expect(summary.averageTotal).toBeCloseTo(3.25);
    expect(summary.peak).toEqual({ ts: T0, total: 3.5 });
    expect(summary.last).toEqual({ ts: T0 + MIN, total: 3 });
    expect(summary.top).toBe('cpu');
    expect(summary.average.lock).toBeCloseTo(1);
  });

  it('T-UI-dbm-1 shares add up to one and the axis ends on a tick', () => {
    const shares = groupShares({ cpu: 3, io: 1, lock: 0, commit_log: 0, network: 0, other: 0 });
    expect(shares.map((s) => s.group)).toEqual(['cpu', 'io']);
    expect(shares.reduce((sum, s) => sum + s.share, 0)).toBeCloseTo(1);
    expect(groupShares({ cpu: 0, io: 0, lock: 0, commit_log: 0, network: 0, other: 0 })).toEqual(
      [],
    );
    expect(niceAxis(7.3)).toEqual({ top: 8, step: 2 });
    expect(niceAxis(0)).toEqual({ top: 1, step: 0.25 });
  });
});

function key(id: string, blockedBy: string[] = [], waitMs: number | null = null): LockKey {
  return { id, blockedBy, waitMs };
}

describe('T-UI-dbm-2 lock chains', () => {
  it('T-UI-dbm-2 builds chains under the root blocker, most harmful root first', () => {
    const forest = buildLockForest(
      [
        key('10'),
        key('11', ['10'], 5_000),
        key('12', ['11'], 4_000),
        key('13', ['10'], 9_000),
        key('20'),
        key('21', ['20'], 60_000),
        key('30'),
      ],
      (k) => k,
    );
    expect(forest.blockedCount).toBe(4);
    expect(forest.roots.map((r) => r.id)).toEqual(['10', '20']);
    const root = forest.roots[0];
    expect(root?.blockedTotal).toBe(3);
    expect(root?.maxWaitMs).toBe(9_000);
    // Children by longest wait first.
    expect(root?.children.map((c) => c.id)).toEqual(['13', '11']);
    expect(flattenForest(forest.roots).map((n) => [n.id, n.depth])).toEqual([
      ['10', 0],
      ['13', 1],
      ['11', 1],
      ['12', 2],
      ['20', 0],
      ['21', 1],
    ]);
    expect(flattenForest(forest.roots, new Set(['10'])).map((n) => n.id)).toEqual([
      '10',
      '20',
      '21',
    ]);
  });

  it('T-UI-dbm-2 a blocker outside the snapshot is a placeholder; other blockers are listed', () => {
    const forest = buildLockForest([key('5', ['99', '7']), key('7')], (k) => k);
    const root = forest.roots.find((r) => r.id === '99');
    expect(root?.session).toBeNull();
    expect(root?.children[0]?.alsoBlockedBy).toEqual(['7']);
  });

  it('T-UI-dbm-2 a cycle is broken at its smallest member and marked', () => {
    const forest = buildLockForest([key('3', ['4']), key('4', ['5']), key('5', ['3'])], (k) => k);
    expect(forest.cycles).toEqual([['3', '4', '5']]);
    expect(forest.roots.map((r) => r.id)).toEqual(['3']);
    expect(flattenForest(forest.roots).every((n) => n.inCycle)).toBe(true);
    expect(forest.roots[0]?.blockedTotal).toBe(2);
  });

  it('T-UI-dbm-2 the session wait is the time in the blocked state', () => {
    const at = T0;
    const keyOf = lockKeyOf(at);
    expect(keyOf(session('1', { blockedBy: ['2'], stateSince: at - 7_000 })).waitMs).toBe(7_000);
    expect(keyOf(session('2', { stateSince: at - 7_000 })).waitMs).toBeNull();
  });
});

const PG_PLAN = JSON.stringify([
  {
    Plan: {
      'Node Type': 'Hash Join',
      'Join Type': 'Inner',
      'Total Cost': 100,
      'Plan Rows': 10,
      Plans: [
        { 'Node Type': 'Seq Scan', 'Relation Name': 'orders', 'Total Cost': 60, 'Plan Rows': 1000 },
        {
          'Node Type': 'Hash',
          'Total Cost': 20,
          Plans: [
            {
              'Node Type': 'Index Scan',
              'Relation Name': 'customers',
              'Index Name': 'customers_pkey',
              'Total Cost': 15,
              'Index Cond': '(id = $1)',
            },
          ],
        },
      ],
    },
  },
]);

describe('T-UI-dbm-3 execution plans', () => {
  it('T-UI-dbm-3 PostgreSQL JSON: operations, objects, own costs and shares', () => {
    const plan = parsePlan('postgresql_json', PG_PLAN);
    expect(plan?.nodeCount).toBe(4);
    expect(plan?.totalCost).toBe(100);
    const root = plan?.root;
    if (root === undefined) throw new Error('no plan');
    expect(root.operation).toBe('Hash Join (Inner)');
    expect(root.category).toBe('join');
    const scan = root.children[0];
    expect(scan?.object).toBe('orders');
    expect(scan?.category).toBe('scan');
    const index = root.children[1]?.children[0];
    expect(index?.index).toBe('customers_pkey');
    expect(index?.details).toContainEqual(['Index Cond', '(id = $1)']);
    const own = ownCosts(root);
    expect(own.get('0')).toBe(20);
    expect(own.get('0.1')).toBe(5);
    const shares = costShares(root);
    const sum = [...shares.values()].reduce<number>((s, v) => s + (v ?? 0), 0);
    expect(sum).toBeCloseTo(1);
    expect(shares.get('0.0')).toBeCloseTo(0.6);
    expect(costliestNode(root)?.id).toBe('0.0');
    expect(planRows(root, new Set(['0.1'])).map((r) => r.node.id)).toEqual(['0', '0.0', '0.1']);
  });

  it('T-UI-dbm-3 MySQL JSON (format 1): table access with read and eval costs', () => {
    const plan = parsePlan(
      'mysql_json',
      JSON.stringify({
        query_block: {
          select_id: 1,
          cost_info: { query_cost: '12.5' },
          table: {
            table_name: 'orders',
            access_type: 'ALL',
            rows_examined_per_scan: 100,
            rows_produced_per_join: 10,
            cost_info: { read_cost: '10.0', eval_cost: '2.5', prefix_cost: '12.5' },
          },
        },
      }),
    );
    const table = plan?.root.children[0];
    expect(table?.operation).toBe('Table scan');
    expect(table?.object).toBe('orders');
    expect(table?.ownCost).toBe(12.5);
    expect(table?.rows).toBe(10);
  });

  it('T-UI-dbm-3 MySQL JSON (format 2) and SQL Server showplan XML', () => {
    const v2 = parsePlan(
      'mysql_json',
      JSON.stringify({
        operation: 'Nested loop inner join',
        estimated_total_cost: 8,
        inputs: [
          {
            operation: 'Table scan on o',
            table_name: 'o',
            access_type: 'table',
            estimated_total_cost: 3,
          },
          {
            operation: 'Index lookup on c',
            table_name: 'c',
            index_name: 'PRIMARY',
            access_type: 'index',
            estimated_total_cost: 4,
          },
        ],
      }),
    );
    expect(v2?.root.children.map((c) => c.category)).toEqual(['scan', 'index']);
    const xml = `<?xml version="1.0"?><ShowPlanXML xmlns="http://schemas.microsoft.com/sqlserver/2004/07/showplan"><BatchSequence><Batch><Statements><StmtSimple><QueryPlan>
      <RelOp NodeId="0" PhysicalOp="Nested Loops" LogicalOp="Inner Join" EstimatedTotalSubtreeCost="0.5" EstimateRows="10">
        <NestedLoops>
          <RelOp NodeId="1" PhysicalOp="Clustered Index Scan" LogicalOp="Clustered Index Scan" EstimatedTotalSubtreeCost="0.3" EstimateRows="100">
            <IndexScan><Object Schema="[dbo]" Table="[Orders]" Index="[PK_Orders]"/></IndexScan>
          </RelOp>
          <RelOp NodeId="2" PhysicalOp="Index Seek" LogicalOp="Index Seek" EstimatedTotalSubtreeCost="0.1" EstimateRows="1">
            <IndexScan><Object Schema="[dbo]" Table="[Customers]" Index="[IX_C]"/></IndexScan>
          </RelOp>
        </NestedLoops>
      </RelOp></QueryPlan></StmtSimple></Statements></Batch></BatchSequence></ShowPlanXML>`;
    const ss = parsePlan('sqlserver_xml', xml);
    expect(ss?.root.operation).toBe('Nested Loops');
    expect(ss?.root.children.map((c) => c.object)).toEqual(['[dbo].[Orders]', '[dbo].[Customers]']);
    expect(ss?.root.children[1]?.index).toBe('[IX_C]');
    expect(ownCosts(ss?.root ?? fail()).get('0')).toBeCloseTo(0.1);
    // A document that is not XML is not a plan.
    expect(parsePlan('sqlserver_xml', '<ShowPlanXML><unclosed>')).toBeNull();
  });

  it('T-UI-dbm-3 showplan XML is read without a DOM: entities, prefixes, limits', () => {
    const doc = parseXml(
      '<?xml version="1.0"?><!-- c --><sp:Root xmlns:sp="urn:x"><A v="a &lt;b&gt; &amp; &#65;&#x42; &quot;q&quot;"/>' +
        "<B w='1'><![CDATA[<C/>]]><D/></B></sp:Root>",
    );
    expect(doc?.localName).toBe('Root');
    expect(doc?.children.map((c) => c.localName)).toEqual(['A', 'B']);
    expect(attr(doc?.children[0] ?? null, 'v')).toBe('a <b> & AB "q"');
    expect(doc === null ? null : firstDescendant(doc, 'D')?.localName).toBe('D');
    // CDATA text is not an element; a DOCTYPE with an internal subset is refused (no entity expansion).
    expect(doc === null ? null : firstDescendant(doc, 'C')).toBeNull();
    expect(parseXml('<!DOCTYPE r [<!ENTITY e "x">]><r>&e;</r>')).toBeNull();
    expect(parseXml('<a></b>')).toBeNull();
    expect(parseXml('<a/><b/>')).toBeNull();
    expect(parseXml('<a x=1/>')).toBeNull();
    expect(parseXml('<a>'.repeat(XML_DEPTH_MAX + 1) + '</a>'.repeat(XML_DEPTH_MAX + 1))).toBeNull();
    expect(parseXml(`<r>${'<e/>'.repeat(XML_ELEMENTS_MAX)}</r>`)).toBeNull();
    expect(parseXml(`<r>${'<e/>'.repeat(100)}</r>`)?.children).toHaveLength(100);
  });

  it('T-UI-dbm-3 Oracle V$SQL_PLAN rows: parent links and positions', () => {
    const plan = parsePlan(
      'oracle_rows_json',
      JSON.stringify([
        { ID: 0, OPERATION: 'SELECT STATEMENT', COST: 9 },
        { ID: 1, PARENT_ID: 0, OPERATION: 'HASH JOIN', COST: 9, CARDINALITY: 5 },
        {
          ID: 3,
          PARENT_ID: 1,
          POSITION: 2,
          OPERATION: 'INDEX',
          OPTIONS: 'RANGE SCAN',
          OBJECT_OWNER: 'APP',
          OBJECT_NAME: 'IX_ORD',
          COST: 2,
        },
        {
          ID: 2,
          PARENT_ID: 1,
          POSITION: 1,
          OPERATION: 'TABLE ACCESS',
          OPTIONS: 'FULL',
          OBJECT_OWNER: 'APP',
          OBJECT_NAME: 'ORDERS',
          COST: 5,
          ACCESS_PREDICATES: '"O"."ID"=:1',
        },
      ]),
    );
    const join = plan?.root.children[0];
    expect(join?.children.map((c) => c.operation)).toEqual([
      'TABLE ACCESS FULL',
      'INDEX RANGE SCAN',
    ]);
    expect(join?.children[0]?.object).toBe('APP.ORDERS');
    expect(join?.children[1]?.index).toBe('APP.IX_ORD');
    expect(join?.children[0]?.details).toContainEqual(['ACCESS_PREDICATES', '"O"."ID"=:1']);
    expect(parsePlan('oracle_rows_json', '[]')).toBeNull();
    expect(parsePlan('unknown_format', '{}')).toBeNull();
  });
});

function fail(): never {
  throw new Error('missing');
}

function row(signature: string, overrides: Partial<QueryMetricRow> = {}): QueryMetricRow {
  return {
    signature,
    text: untrusted(`SELECT ${signature}`),
    textTruncated: false,
    procedure: null,
    database: null,
    user: null,
    calls: 10,
    totalTimeMs: 100,
    rows: 20,
    errors: 0,
    engine: {},
    ...overrides,
  };
}

describe('T-UI-dbm-4 query metric rows', () => {
  it('T-UI-dbm-4 derives average, rows per call and time share; Other stays last', () => {
    const views = viewRows([
      row('1', { totalTimeMs: 300, calls: 3 }),
      row(OTHER_SIGNATURE, { totalTimeMs: 500, text: null }),
      row('2', { totalTimeMs: 200, calls: 0 }),
      row('3', { totalTimeMs: null }),
    ]);
    expect(views[0]?.avgTimeMs).toBe(100);
    expect(views[0]?.timeShare).toBeCloseTo(0.3);
    expect(views[2]?.avgTimeMs).toBeNull();
    const sorted = sortQueryRows(views, 'total_time');
    expect(sorted.map((r) => r.signature)).toEqual(['1', '2', '3', OTHER_SIGNATURE]);
    expect(sortQueryRows(views, 'total_time', false).map((r) => r.signature)).toEqual([
      '2',
      '1',
      '3',
      OTHER_SIGNATURE,
    ]);
  });

  it('T-UI-dbm-4 engine columns: only reported ones, units, memory grants in bytes', () => {
    const rows = [
      row('1', { engine: { shared_blks_hit: 10, wal_bytes: null } }),
      row('2', { engine: { temp_blks_written: 4 } }),
    ];
    expect(reportedEngineColumns('postgresql', rows)).toEqual([
      'shared_blks_hit',
      'temp_blks_written',
    ]);
    expect(engineColumnUnit('blk_read_time_ms')).toBe('ms');
    expect(engineColumnUnit('wal_bytes')).toBe('bytes');
    expect(engineColumnUnit('physical_read_bytes')).toBe('bytes');
    expect(engineColumnUnit('logical_reads')).toBe('count');
    expect(engineColumnValue('memory_grant_kb', 2)).toBe(2048);
    expect(sortQueryRows(viewRows(rows), 'temp_blks_written').map((r) => r.signature)).toEqual([
      '2',
      '1',
    ]);
  });

  it('T-UI-dbm-4 text filter and SQL Server stored procedures', () => {
    const views = viewRows([
      row('1', { procedure: untrusted('dbo.usp_orders'), totalTimeMs: 50 }),
      row('2', { procedure: untrusted('dbo.usp_orders'), totalTimeMs: 70 }),
      row('3', { procedure: untrusted('dbo.usp_pay'), totalTimeMs: 300 }),
      row('4'),
      row(OTHER_SIGNATURE),
    ]);
    const groups = groupByProcedure(views);
    expect(groups.map((g) => [g.procedure, g.totalTimeMs, g.statements.length])).toEqual([
      ['dbo.usp_pay', 300, 1],
      ['dbo.usp_orders', 120, 2],
    ]);
    expect(filterQueryRows(views, 'usp_pay').map((r) => r.signature)).toEqual([
      '3',
      OTHER_SIGNATURE,
    ]);
    expect(filterQueryRows(views, ' ').length).toBe(5);
  });
});

function setting(
  name: string,
  value: string | null,
  defaultValue: string | null,
  extra: Partial<SettingRow> = {},
): SettingRow {
  return {
    name: untrusted(name),
    value: value === null ? null : untrusted(value),
    unit: null,
    defaultValue: defaultValue === null ? null : untrusted(defaultValue),
    source: null,
    pendingRestart: false,
    lastChangedAt: null,
    ...extra,
  };
}

describe('T-UI-dbm-5 settings', () => {
  it('T-UI-dbm-5 compares with defaults across spellings and counts the views', () => {
    expect(differsFromDefault(setting('a', 'on', 'true'))).toBe(false);
    expect(differsFromDefault(setting('a', '128', '128.0'))).toBe(false);
    expect(differsFromDefault(setting('a', 'OFF', 'on'))).toBe(true);
    expect(differsFromDefault(setting('a', '1', null))).toBeNull();
    const rows = [
      setting('work_mem', '64MB', '4MB'),
      setting('autovacuum', 'on', 'on'),
      setting('shared_buffers', '128MB', '128MB', { pendingRestart: true }),
      setting('custom', 'x', null),
    ];
    expect(visibleSettings(rows, 'changed').map((r) => r.name)).toEqual([
      'shared_buffers',
      'work_mem',
    ]);
    expect(visibleSettings(rows, 'all', 'AUTO').map((r) => r.name)).toEqual(['autovacuum']);
    expect(settingCounts(rows)).toEqual({
      all: 4,
      changed: 2,
      pendingRestart: 1,
      unknownDefault: 1,
    });
    const changes = recentChanges(
      [
        { name: untrusted('a'), at: T0, from: null, to: null },
        { name: untrusted('b'), at: T0 + MIN, from: null, to: null },
      ],
      T0 + 1,
    );
    expect(changes.map((c) => c.name)).toEqual(['b']);
  });
});

function item(
  id: string,
  status: CollectionItem['status'],
  capability: CollectionItem['capability'] = null,
): CollectionItem {
  return { item: id, status, capability, reason: null, lastRunAt: null, lastOkAt: null };
}

const SCRIPT: InstallScript = {
  steps: [
    {
      purpose: untrusted('Create the monitoring account.\nIt only reads.'),
      sql: untrusted("CREATE USER argos_monitor WITH PASSWORD '<password>';"),
      connectAs: untrusted('a superuser'),
      database: null,
      requiredFor: ['connection'],
    },
    {
      purpose: untrusted('Read query statistics.'),
      sql: untrusted('CREATE EXTENSION IF NOT EXISTS pg_stat_statements;'),
      connectAs: untrusted('a superuser'),
      database: untrusted('postgres'),
      requiredFor: ['query_metrics', 'pg_plans'],
    },
  ],
  notes: [],
};

describe('T-UI-dbm-6 collection state and setup SQL', () => {
  it('T-UI-dbm-6 capabilities, item order by kind and the worst capability', () => {
    expect(capabilityOf(item('x', 'warning'))).toBe('reduced');
    expect(capabilityOf(item('x', 'ok', 'reduced'))).toBe('reduced');
    expect(capabilityOf(item('x', 'unknown'))).toBeNull();
    expect(itemKind('pg_query_metrics')).toBe('query_metrics');
    expect(itemKind('sqlserver_deadlocks')).toBe('deadlocks');
    expect(
      sortItems([item('zz_custom', 'ok'), item('pg_activity', 'ok'), item('connection', 'ok')]).map(
        (i) => i.item,
      ),
    ).toEqual(['connection', 'pg_activity', 'zz_custom']);
    expect(worstCapability([item('a', 'ok'), item('b', 'warning'), item('c', 'unknown')])).toBe(
      'reduced',
    );
    expect(worstCapability([])).toBeNull();
  });

  it('T-UI-dbm-6 the fix SQL of an item and the copied script with reasons as comments', () => {
    expect(stepsFor(SCRIPT, 'pg_query_metrics')).toHaveLength(1);
    expect(stepsFor(SCRIPT, 'plans')).toHaveLength(1);
    expect(stepsFor(SCRIPT, 'settings')).toHaveLength(0);
    const text = scriptText(SCRIPT, (step, i) => `${String(i + 1)}. ${step.purpose}`);
    expect(text).toBe(
      "-- 1. Create the monitoring account.\n-- It only reads.\nCREATE USER argos_monitor WITH PASSWORD '<password>';\n\n" +
        '-- 2. Read query statistics.\nCREATE EXTENSION IF NOT EXISTS pg_stat_statements;\n',
    );
    expect(needsPassword(SCRIPT)).toBe(true);
    expect(needsPassword({ steps: SCRIPT.steps.slice(1), notes: [] })).toBe(false);
  });

  it('T-UI-dbm-6 the script version of a reported server version', () => {
    expect(installVersionOf('postgresql', '16.4')).toBe('16');
    expect(installVersionOf('mysql', '8.0.36')).toBe('8.0');
    expect(installVersionOf('mysql', '8.4.1')).toBe('8.4');
    expect(installVersionOf('postgresql', null)).toBeNull();
  });

  it("T-UI-dbm-28 script versions are in the reader's major[.minor] form, named as operators know them", () => {
    // The reader accepts major[.minor] only: SQL Server by major version, Oracle by release.
    const form = /^[0-9]{1,3}(?:\.[0-9]{1,3})?$/;
    for (const vendor of ['postgresql', 'mysql', 'sqlserver', 'oracle'] as const) {
      for (const v of INSTALL_VERSIONS[vendor]) {
        expect(v.value).toMatch(form);
      }
    }
    expect(INSTALL_VERSIONS.sqlserver.find((v) => v.value === '16')?.label).toBe('2022');
    expect(INSTALL_VERSIONS.oracle.find((v) => v.value === '23')?.label).toBe('23ai');
    // Reported major.minor (TargetHealth), product years and release names.
    expect(installVersionOf('sqlserver', '16.0')).toBe('16');
    expect(installVersionOf('sqlserver', '2019')).toBe('15');
    expect(installVersionOf('oracle', '19.0')).toBe('19');
    expect(installVersionOf('oracle', '19.21.0.0.0')).toBe('19');
    expect(installVersionOf('oracle', '23ai')).toBe('23');
    expect(installVersionOf('postgresql', '9.6')).toBe('9.6');
    expect(installVersionOf('postgresql', '9.6.24')).toBe('9.6');
    // A version the scripts do not know (MariaDB 10.11, PostgreSQL 9.5): the newest is offered.
    expect(installVersionOf('mysql', '10.11.5')).toBeNull();
    expect(installVersionOf('postgresql', '9.5')).toBeNull();
    expect(installVersionOf('postgresql', 'beta')).toBeNull();
  });
});

function session(id: string, overrides: Partial<ActiveSessionView> = {}): ActiveSessionView {
  return {
    id,
    database: untrusted('shop'),
    user: untrusted('app'),
    application: null,
    client: null,
    state: 'active',
    background: false,
    waitGroup: null,
    waitEvent: null,
    transactionStart: null,
    statementStart: null,
    stateSince: null,
    signature: null,
    text: null,
    textTruncated: false,
    blockedBy: [],
    ...overrides,
  };
}

describe('T-UI-dbm-7 active sessions', () => {
  const sessions = [
    session('1', { state: 'idle_in_transaction', transactionStart: T0 - 600_000 }),
    session('2', { blockedBy: ['1'], waitGroup: 'lock', statementStart: T0 - 30_000 }),
    session('3', { state: 'idle' }),
    session('4', { background: true, user: untrusted('postgres') }),
    session('5', { statementStart: T0 - 5_000, text: untrusted('SELECT * FROM orders') }),
  ];

  it('T-UI-dbm-7 state names and counts', () => {
    expect(parseSessionState('idle in transaction')).toBe('idle_in_transaction');
    expect(parseSessionState('ACTIVE')).toBe('active');
    expect(parseSessionState('fastpath function call')).toBe('other');
    const counts = countSessions(sessions);
    expect(counts.byState).toEqual({ active: 3, idle_in_transaction: 1, idle: 1, other: 0 });
    expect(counts.blocked).toBe(1);
    expect(counts.blockers).toBe(1);
    expect(counts.background).toBe(1);
    expect(counts.byWaitGroup.lock).toBe(1);
    // An active session without a wait event is on CPU.
    expect(counts.byWaitGroup.cpu).toBe(1);
  });

  it('T-UI-dbm-7 filters keep blockers, sorts by statement time', () => {
    const base = { db: null, user: null, q: null, includeIdle: false, includeBackground: false };
    expect(filterSessions(sessions, base).map((s) => s.id)).toEqual(['1', '2', '5']);
    expect(
      filterSessions(sessions, { ...base, includeIdle: true, includeBackground: true }),
    ).toHaveLength(5);
    expect(filterSessions(sessions, { ...base, q: 'orders' }).map((s) => s.id)).toEqual(['5']);
    expect(
      filterSessions(sessions, { ...base, user: 'postgres', includeBackground: true }).map(
        (s) => s.id,
      ),
    ).toEqual(['4']);
    expect(
      sortSessions(sessions, 'duration', T0)
        .map((s) => s.id)
        .slice(0, 2),
    ).toEqual(['2', '5']);
    expect(sortSessions(sessions, 'transaction', T0)[0]?.id).toBe('1');
  });
});

function summaryRow(overrides: Partial<DbmSummaryRow> = {}): DbmSummaryRow {
  return {
    entity_id: '1',
    load: null,
    load_by_wait_group: {},
    avg_latency_ms: null,
    calls_per_second: null,
    blocked_ratio: null,
    connections_used: null,
    connections_max: null,
    connection_usage: null,
    collection_status: 'unknown',
    calling_services: 0,
    replication_role: null,
    role_changed_at: null,
    cluster_entity_id: null,
    status: null,
    alert_severity: null,
    alerts_firing: 0,
    alert_event_id: null,
    longest_running_seconds: null,
    longest_blocking_seconds: null,
    replication_lag_seconds: null,
    load_trend: [],
    ...overrides,
  };
}

describe('T-UI-dbm-8 database list columns and filters', () => {
  it('T-UI-dbm-8 load split, total-only load and connection usage', () => {
    expect(
      loadByGroup(
        summaryRow({ load_by_wait_group: { CPU: 1, cpu: 0.5, Lock: 2, io: Number.NaN } }),
      ),
    ).toEqual({
      cpu: 1.5,
      lock: 2,
    });
    expect(loadByGroup(summaryRow({ load: 3 }))).toEqual({ other: 3 });
    expect(loadByGroup(summaryRow())).toBeNull();
    expect(loadByGroup(undefined)).toBeNull();
    expect(loadTotal({ cpu: 1.5, lock: 2 })).toBe(3.5);
    expect(connectionUsage(summaryRow({ connections_used: 40, connections_max: 100 }))).toBe(0.4);
    expect(
      connectionUsage(
        summaryRow({ connection_usage: 0.9, connections_used: 1, connections_max: 100 }),
      ),
    ).toBe(0.9);
    expect(connectionUsage(summaryRow({ connections_used: 40, connections_max: 0 }))).toBeNull();
  });

  it('T-UI-dbm-8 tag options, the tag filter and calling applications', () => {
    const rows = [
      {
        tags: [
          [untrusted('tier'), untrusted('gold')],
          [untrusted('env'), untrusted('prod')],
        ],
      },
      { tags: [[untrusted('tier'), untrusted('gold')]] },
    ] as unknown as Parameters<typeof tagOptions>[0];
    expect(tagOptions(rows)).toEqual(['env=prod', 'tier=gold']);
    const first = rows[0];
    if (first === undefined) throw new Error('no row');
    expect(hasTag(first, 'env=prod')).toBe(true);
    expect(hasTag(first, 'env=dev')).toBe(false);
    expect(hasTag(first, null)).toBe(true);
    expect(
      callerApps([
        { id: 's1', kind: 'service', name: null, appId: 3, env: null, memberCount: 0 },
        { id: 's2', kind: 'service', name: null, appId: 1, env: null, memberCount: 0 },
        { id: 's3', kind: 'service', name: null, appId: 3, env: null, memberCount: 0 },
        { id: 's4', kind: 'service', name: null, appId: null, env: null, memberCount: 0 },
      ]),
    ).toEqual([1, 3]);
  });
});
