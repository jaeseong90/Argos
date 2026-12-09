// SPDX-License-Identifier: Apache-2.0
//
// T-UI-034 (F-U15, docs/15 §9.14, ADR-0010 C-266): the dashboard definition this UI reads and
// writes follows the server's rules (DashboardDefinitions.java): strict parsing (unknown fields,
// types and data choices outside the closed lists refuse the definition), the minimal JSON it sends,
// the variables a widget's references resolve to, and the templates are valid definitions.
// Requirements (test/README.md §5): { type: 'req', description: 'F-U15' }
import { describe, expect, it } from 'vitest';

import {
  APPS_VARIABLE,
  INSTANCE_VARIABLE,
  MAX_WIDGETS,
  newWidgetId,
  parseDefinition,
  resolveApps,
  resolveInstance,
  serializeDefinition,
  type Definition,
} from './definition';
import { TEMPLATE_KINDS, templateDefinition, templateTitleKey } from './templates';

export const REQ = { type: 'req', description: 'F-U15' };

const VALID = {
  version: 1,
  variables: { apps: [3, 5], env: 'prod', instance: 12 },
  widgets: [
    {
      id: 'w1',
      type: 'timeseries',
      title: 'TPS',
      x: 0,
      y: 0,
      w: 6,
      h: 2,
      options: { source: 'app', app: '$apps', series: ['tps', 'p95_ms'], instance: '$instance' },
    },
    {
      id: 'w2',
      type: 'timeseries',
      title: 'Heap',
      x: 6,
      y: 0,
      w: 6,
      h: 2,
      options: {
        source: 'instance',
        instance: 12,
        metrics: ['jvm_memory_used_bytes{area="heap"}'],
      },
    },
    {
      id: 'w3',
      type: 'number',
      title: 'Errors',
      x: 0,
      y: 2,
      w: 3,
      h: 1,
      options: { app: 3, metric: 'error_rate', warn: 0.05, critical: 0.15, direction: 'above' },
    },
    {
      id: 'w4',
      type: 'toplist',
      title: '',
      x: 3,
      y: 2,
      w: 3,
      h: 2,
      options: { app: '$apps', stats: 'services', sort: 'p95_ms', limit: 5 },
    },
    {
      id: 'w5',
      type: 'table',
      x: 6,
      y: 2,
      w: 6,
      h: 2,
      options: { app: 3, stats: 'errors', sort: 'last_seen', limit: 20 },
    },
    { id: 'w6', type: 'xlog', x: 0, y: 4, w: 6, h: 3, options: { app: '$apps' } },
    { id: 'w7', type: 'active', x: 6, y: 4, w: 3, h: 3, options: { app: 3 } },
    { id: 'w8', type: 'alerts', x: 9, y: 4, w: 3, h: 3, options: { app: null } },
    {
      id: 'w9',
      type: 'note',
      x: 0,
      y: 7,
      w: 12,
      h: 1,
      options: { text: '<img src=x onerror=alert(1)>\nline two' },
    },
  ],
};

function clone(): typeof VALID {
  return structuredClone(VALID);
}

describe('T-UI-034 dashboard definition (docs/15 §9.14)', () => {
  it('parses every widget type with both time series sources and the variables', () => {
    const parsed = parseDefinition(VALID);
    expect(parsed).not.toBeNull();
    expect(parsed?.widgets.map((w) => w.type)).toEqual([
      'timeseries',
      'timeseries',
      'number',
      'toplist',
      'table',
      'xlog',
      'active',
      'alerts',
      'note',
    ]);
    // Strings are data: the note keeps its markup characters as typed.
    const note = parsed?.widgets[8];
    expect(note?.type === 'note' ? note.options.text : null).toBe(
      '<img src=x onerror=alert(1)>\nline two',
    );
  });

  it('refuses unknown fields at every level, unknown types, series and sorts, and newer versions', () => {
    const cases: ((d: ReturnType<typeof clone>) => void)[] = [
      (d) => Object.assign(d, { query: 'SELECT 1' }),
      (d) => Object.assign(d.variables, { service: 'x' }),
      (d) => Object.assign(d.widgets[0] ?? {}, { color: 'red' }),
      (d) => Object.assign(d.widgets[0]?.options ?? {}, { series: ['rows_read'] }),
      (d) => Object.assign(d.widgets[3]?.options ?? {}, { stats: 'errors' }),
      (d) => Object.assign(d.widgets[4]?.options ?? {}, { sort: 'p95_ms' }),
      (d) => Object.assign(d.widgets[5] ?? {}, { type: 'html' }),
      (d) => Object.assign(d.widgets[6]?.options ?? {}, { expr: 'rate(x[5m])' }),
      (d) => Object.assign(d, { version: 2 }),
    ];
    for (const change of cases) {
      const d = clone();
      change(d);
      expect(parseDefinition(d)).toBeNull();
    }
  });

  it('refuses positions outside the 12-column grid and sizes outside 2-12 × 1-4', () => {
    const rects = [
      { x: 12, w: 2 },
      { x: 8, w: 6 },
      { w: 1 },
      { w: 13 },
      { h: 0 },
      { h: 5 },
      { y: -1 },
      { x: 1.5 },
    ];
    for (const rect of rects) {
      const d = clone();
      Object.assign(d.widgets[0] ?? {}, rect);
      expect(parseDefinition(d)).toBeNull();
    }
  });

  it('refuses more than 50 widgets, duplicate ids and thresholds in the wrong order', () => {
    const many = {
      version: 1,
      widgets: Array.from({ length: MAX_WIDGETS + 1 }, (_, i) => ({
        id: `n${String(i)}`,
        type: 'note',
        x: 0,
        y: i,
        w: 2,
        h: 1,
        options: { text: '' },
      })),
    };
    expect(parseDefinition(many)).toBeNull();
    expect(
      parseDefinition({ ...many, widgets: many.widgets.slice(0, MAX_WIDGETS) }),
    ).not.toBeNull();

    const duplicate = clone();
    Object.assign(duplicate.widgets[1] ?? {}, { id: 'w1' });
    expect(parseDefinition(duplicate)).toBeNull();

    const order = clone();
    Object.assign(order.widgets[2]?.options ?? {}, { warn: 0.5, critical: 0.1 });
    expect(parseDefinition(order)).toBeNull();
  });

  it('serializes the minimal JSON the API takes and parses it back unchanged', () => {
    const parsed = parseDefinition(VALID) as Definition;
    const json = serializeDefinition(parsed);
    expect(json).toEqual({
      ...VALID,
      // An absent title is written as the empty string.
      widgets: VALID.widgets.map((w) => ({ ...w, title: 'title' in w ? w.title : '' })),
    });
    const again = parseDefinition(json);
    expect(again).not.toBeNull();
    expect(serializeDefinition(again as Definition)).toEqual(json);
  });

  it('resolves $apps and $instance to the variables bar choices', () => {
    const variables = { apps: [3, 5], env: null, instance: 12 };
    expect(resolveApps(APPS_VARIABLE, variables)).toEqual([3, 5]);
    expect(resolveApps(7, variables)).toEqual([7]);
    expect(resolveApps(null, variables)).toEqual([]);
    expect(resolveInstance(INSTANCE_VARIABLE, variables)).toBe(12);
    expect(resolveInstance(INSTANCE_VARIABLE, { ...variables, instance: null })).toBeNull();
    expect(resolveInstance(4, variables)).toBe(4);
  });

  it('gives a new widget an id the definition does not use', () => {
    expect(newWidgetId([{ id: 'w1' }, { id: 'w2' }])).toBe('w3');
    expect(newWidgetId([{ id: 'w2' }])).toBe('w3');
    expect(newWidgetId([])).toBe('w1');
  });

  it.each(TEMPLATE_KINDS)(
    'template %s is a valid definition on $apps with the chosen applications',
    (kind) => {
      const definition = templateDefinition(kind, (key) => `title ${key}`, [4, 9]);
      const parsed = parseDefinition(serializeDefinition(definition));
      expect(parsed).not.toBeNull();
      expect(parsed?.variables?.apps).toEqual([4, 9]);
      expect(parsed?.widgets.length).toBeGreaterThan(0);
      for (const widget of parsed?.widgets ?? []) {
        if ('app' in widget.options) {
          // The network operations template lists every open alert (no application, docs/25 §4.1).
          expect(widget.options.app).toBe(kind === 'network' ? null : APPS_VARIABLE);
        }
      }
    },
  );
});

describe('template widget titles in the screen language (ADR-0010 C-271 round 3)', () => {
  const catalogs: Record<string, Record<string, string>> = {
    en: { 'templates.widgets.throughput': 'Throughput', 'templates.widgets.tps': 'TPS' },
    ko: { 'templates.widgets.throughput': '처리량' },
  };
  const resource = (language: string, key: string): unknown => catalogs[language]?.[key];

  it('recognises an untouched template title in English or Korean, not a changed one', () => {
    expect(templateTitleKey('Throughput', resource)).toBe('throughput');
    expect(templateTitleKey('처리량', resource)).toBe('throughput');
    expect(templateTitleKey('TPS', resource)).toBe('tps');
    expect(templateTitleKey('Throughput of checkout', resource)).toBeNull();
    expect(templateTitleKey('', resource)).toBeNull();
  });
});

// T-UI-415 (docs/25 §4.1, ADR-0011 C-322): the four view widgets follow the server's rules
// (DashboardDefinitions VIEW_MIN_SIZE, VIEW_MAX_HEIGHT and the option checks): their smallest size,
// up to 8 rows, map `all` or a saved map id, 1 to 4 distinct racks, the status board's kinds, filters
// and the device type filter only for network devices. A reference that no longer exists still
// parses (the widget shows "Deleted").
describe('T-UI-415 view widgets (docs/25 §4.1)', () => {
  const MAP = '0f0e0d0c-0b0a-4090-8070-605040302010';
  const ROOM = '1f0e0d0c-0b0a-4090-8070-605040302010';
  const RACK = '2f0e0d0c-0b0a-4090-8070-605040302010';
  const RACK2 = '3f0e0d0c-0b0a-4090-8070-605040302010';

  function view(widget: Record<string, unknown>): unknown {
    return { version: 1, widgets: [{ id: 'v1', title: null, x: 0, y: 0, ...widget }] };
  }

  it('T-UI-415 parses the four view widgets at their smallest size and up to 8 rows', () => {
    const valid = [
      { type: 'network_topology', w: 6, h: 4, options: { map: 'all' } },
      {
        type: 'network_topology',
        w: 12,
        h: 8,
        options: { map: MAP, labels: 'never', problems_only: true },
      },
      { type: 'facility_room', w: 4, h: 3, options: { room: ROOM } },
      { type: 'facility_rack', w: 3, h: 4, options: { racks: [RACK], face: 'both' } },
      { type: 'facility_rack', w: 6, h: 8, options: { racks: [RACK, RACK2] } },
      { type: 'status_grid', w: 3, h: 2, options: { kind: 'host' } },
      {
        type: 'status_grid',
        w: 6,
        h: 2,
        options: {
          kind: 'network_device',
          team: ['net'],
          namespace: ['dc1'],
          type: ['switch'],
          tag: ['role:core'],
          sort: 'name',
        },
      },
    ];
    for (const widget of valid) {
      expect(parseDefinition(view(widget)), JSON.stringify(widget)).not.toBeNull();
    }
  });

  it('T-UI-415 refuses sizes below the smallest one, more than 8 rows and 5 rows for others', () => {
    const invalid = [
      { type: 'network_topology', w: 5, h: 4, options: { map: 'all' } },
      { type: 'network_topology', w: 6, h: 3, options: { map: 'all' } },
      { type: 'network_topology', w: 6, h: 9, options: { map: 'all' } },
      { type: 'facility_room', w: 3, h: 3, options: { room: ROOM } },
      { type: 'facility_rack', w: 3, h: 3, options: { racks: [RACK] } },
      { type: 'status_grid', w: 2, h: 2, options: { kind: 'host' } },
      { type: 'status_grid', w: 3, h: 1, options: { kind: 'host' } },
      { type: 'note', w: 4, h: 5, options: { text: 'x' } },
    ];
    for (const widget of invalid) {
      expect(parseDefinition(view(widget)), JSON.stringify(widget)).toBeNull();
    }
  });

  it('T-UI-415 refuses options outside the server rules', () => {
    const invalid = [
      { type: 'network_topology', w: 6, h: 4, options: { map: 'everything' } },
      { type: 'network_topology', w: 6, h: 4, options: { map: MAP.toUpperCase() } },
      { type: 'network_topology', w: 6, h: 4, options: { map: 'all', labels: 'some' } },
      { type: 'facility_room', w: 4, h: 3, options: {} },
      { type: 'facility_rack', w: 3, h: 4, options: { racks: [] } },
      { type: 'facility_rack', w: 3, h: 4, options: { racks: [RACK, RACK] } },
      {
        type: 'facility_rack',
        w: 3,
        h: 4,
        options: { racks: [RACK, RACK2, MAP, ROOM, '4f0e0d0c-0b0a-4090-8070-605040302010'] },
      },
      { type: 'facility_rack', w: 3, h: 4, options: { racks: [RACK], face: 'side' } },
      { type: 'status_grid', w: 3, h: 2, options: { kind: 'service' } },
      { type: 'status_grid', w: 3, h: 2, options: { kind: 'host', type: ['switch'] } },
      { type: 'status_grid', w: 3, h: 2, options: { kind: 'host', team: [' '] } },
      { type: 'status_grid', w: 3, h: 2, options: { kind: 'host', tag: ['a\u0007'] } },
      {
        type: 'status_grid',
        w: 3,
        h: 2,
        options: { kind: 'host', namespace: Array.from({ length: 21 }, (_, i) => `n${String(i)}`) },
      },
      { type: 'status_grid', w: 3, h: 2, options: { kind: 'host', sort: 'state' } },
      { type: 'status_grid', w: 3, h: 2, options: { kind: 'host', extra: 1 } },
    ];
    for (const widget of invalid) {
      expect(parseDefinition(view(widget)), JSON.stringify(widget)).toBeNull();
    }
  });

  it('T-UI-415 round-trips a view widget through the JSON the API takes', () => {
    const definition = parseDefinition(
      view({
        type: 'facility_rack',
        title: 'Racks',
        w: 4,
        h: 6,
        options: { racks: [RACK], face: 'rear' },
      }),
    ) as Definition;
    expect(parseDefinition(serializeDefinition(definition))?.widgets).toEqual(definition.widgets);
  });
});
