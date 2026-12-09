// SPDX-License-Identifier: Apache-2.0
//
// The definition of a user-defined dashboard (docs/15 §9.14, ADR-0010 C-266, docs/14 §4.18): the
// variables (applications, environment, instance), the 12-column grid and the widgets with their
// data choices. The server validates the same rules (DashboardDefinitions.java); this module parses
// what the server returns (zod, strict: an unknown field means a newer format this UI cannot edit)
// and builds new widgets. Widget data comes only from what Argos collects: dashboard API series,
// instance metric names, statistics sort fields and metric queries of the generic metric store (a
// metric name with tag filters, aggregations and group-by keys, ADR-0011 C-295 (2); no query
// language, docs/01 §6.4).
//
// Every string of a definition (titles, note text, metric names) is user content or a collected
// name: it reaches the DOM only through SafeText (docs/16 §9).
import { STATS_SORTS } from '../../api/stats';
import { z } from '../../app/zod';
import type { ValueUnit } from '../../utils/format';

/** The definition format this UI reads and writes. */
export const DEFINITION_VERSION = 1;
export const GRID_COLUMNS = 12;
export const MIN_WIDTH = 2;
export const MIN_HEIGHT = 1;
export const MAX_HEIGHT = 4;
/**
 * Highest view widget (network_topology, facility_room, facility_rack, status_grid; docs/25 §4.1):
 * a map or a rack needs the height (server DashboardDefinitions.VIEW_MAX_HEIGHT).
 */
export const VIEW_MAX_HEIGHT = 8;
export const MAX_WIDGETS = 50;
export const MAX_ROW = MAX_WIDGETS * VIEW_MAX_HEIGHT - 1;
export const MAX_TITLE_CHARS = 120;
export const MAX_DESCRIPTION_CHARS = 500;
export const MAX_WIDGET_TITLE_CHARS = 120;
export const MAX_NOTE_CHARS = 2_000;
export const MAX_METRIC_NAME_CHARS = 256;
export const MAX_APP_SERIES = 4;
export const MAX_INSTANCE_METRICS = 8;
export const MAX_VARIABLE_APPS = 20;
export const MAX_TOPLIST_ROWS = 20;
export const MAX_TABLE_ROWS = 50;
/** Queries of a metric query widget (ADR-0011 C-295 (2)). */
export const MAX_METRIC_QUERIES = 4;
/** Racks of a facility_rack widget (docs/25 §4.1). */
export const MAX_WIDGET_RACKS = 4;
/** Values of one status_grid filter, and characters of one value (server limits). */
export const MAX_GRID_FILTER_VALUES = 20;
export const MAX_GRID_FILTER_VALUE_CHARS = 160;
/** The map of a network_topology widget that shows every visible device. */
export const ALL_DEVICES_MAP = 'all';

/** The application variable: the applications chosen in the variables bar. */
export const APPS_VARIABLE = '$apps';
/** The instance variable: the instance chosen in the variables bar. */
export const INSTANCE_VARIABLE = '$instance';

export const WIDGET_TYPES = [
  'timeseries',
  'number',
  'toplist',
  'table',
  'xlog',
  'active',
  'alerts',
  'note',
  'metric_query',
  'network_topology',
  'facility_room',
  'facility_rack',
  'status_grid',
] as const;
export type WidgetType = (typeof WIDGET_TYPES)[number];

/** The view widgets of docs/25 §4.1 (maps, rooms, racks, status boards). */
export const VIEW_WIDGET_TYPES = [
  'network_topology',
  'facility_room',
  'facility_rack',
  'status_grid',
] as const satisfies readonly WidgetType[];
export type ViewWidgetType = (typeof VIEW_WIDGET_TYPES)[number];

/** Size limits of a widget type: columns and rows at least, rows at most. */
export interface SizeLimits {
  readonly minW: number;
  readonly minH: number;
  readonly maxH: number;
}

/** The smallest size of the view widgets (docs/25 §4.1, server VIEW_MIN_SIZE). */
export const VIEW_MIN_SIZE: Readonly<
  Record<ViewWidgetType, { readonly w: number; readonly h: number }>
> = {
  network_topology: { w: 6, h: 4 },
  facility_room: { w: 4, h: 3 },
  facility_rack: { w: 3, h: 4 },
  status_grid: { w: 3, h: 2 },
};

export const DEFAULT_LIMITS: SizeLimits = { minW: MIN_WIDTH, minH: MIN_HEIGHT, maxH: MAX_HEIGHT };

/** The size limits of a widget type (other types and none: 2 × 1 up to 12 × 4). */
export function sizeLimits(type: string | null | undefined): SizeLimits {
  const min = (VIEW_MIN_SIZE as Readonly<Record<string, { w: number; h: number } | undefined>>)[
    type ?? ''
  ];
  return min === undefined ? DEFAULT_LIMITS : { minW: min.w, minH: min.h, maxH: VIEW_MAX_HEIGHT };
}

/** Whether a widget type is one of the view widgets. */
export function isViewWidget(type: WidgetType): type is ViewWidgetType {
  return (VIEW_WIDGET_TYPES as readonly string[]).includes(type);
}

/** Series of `GET /apps/{appId}/dashboard` (`data.series`, docs/14 §4.4) with their units. */
export const APP_SERIES = {
  tps: 'rate',
  count: 'count',
  avg_ms: 'ms',
  p95_ms: 'ms',
  p99_ms: 'ms',
  error_rate: 'ratio',
  active: 'count',
  cpu: 'ratio',
  system_cpu: 'ratio',
  heap_used: 'bytes',
  heap_max: 'bytes',
  gc_pause_ms: 'ms',
  tomcat_busy_ratio: 'ratio',
  pool_usage_ratio: 'ratio',
  ext_time_ms: 'ms',
  ext_errors: 'count',
} as const satisfies Readonly<Record<string, ValueUnit>>;
export type AppSeries = keyof typeof APP_SERIES;
export const APP_SERIES_KEYS = Object.keys(APP_SERIES) as AppSeries[];

/** Values of the dashboard API's `data.tiles` a number widget shows (docs/14 §4.4). */
export const NUMBER_METRICS = {
  tps: 'rate',
  count: 'count',
  avg_ms: 'ms',
  p95_ms: 'ms',
  p99_ms: 'ms',
  error_rate: 'ratio',
  active: 'count',
} as const satisfies Readonly<Record<string, ValueUnit>>;
export type NumberMetric = keyof typeof NUMBER_METRICS;
export const NUMBER_METRIC_KEYS = Object.keys(NUMBER_METRICS) as NumberMetric[];

/** Statistics lists of a top list (no error groups: they rank by count only). */
export const TOPLIST_STATS = ['services', 'sql', 'external'] as const;
export const TABLE_STATS = ['services', 'sql', 'external', 'errors'] as const;
export type StatsList = (typeof TABLE_STATS)[number];

/** A sort field of any statistics list. */
export type StatsSortField = (typeof STATS_SORTS)[StatsList][number];

/** Sort fields of a statistics list (the server's, api/stats.ts STATS_SORTS). */
export function statsSorts(stats: StatsList): readonly StatsSortField[] {
  return STATS_SORTS[stats];
}

/** The sort field of a value known to be one (definitions are validated), for its label. */
export function asSortField(sort: string): StatsSortField {
  return sort as StatsSortField;
}

/** The unit of a statistics sort field's values. */
export function sortUnit(sort: string): ValueUnit {
  if (sort.endsWith('_ms')) {
    return 'ms';
  }
  if (sort === 'error_rate' || sort === 'apdex') {
    return 'ratio';
  }
  return 'count';
}

/** A widget's application: an id or the application variable. */
export type AppRef = number | typeof APPS_VARIABLE;
/** A widget's instance: an id or the instance variable. */
export type InstanceRef = number | typeof INSTANCE_VARIABLE;

export interface Variables {
  readonly apps: readonly number[];
  readonly env: string | null;
  readonly instance: number | null;
}

export interface TimeseriesAppOptions {
  readonly source: 'app';
  readonly app: AppRef;
  readonly series: readonly AppSeries[];
  readonly instance?: InstanceRef | null;
}

export interface TimeseriesInstanceOptions {
  readonly source: 'instance';
  readonly instance: InstanceRef;
  readonly metrics: readonly string[];
}

export interface NumberOptions {
  readonly app: AppRef;
  readonly metric: NumberMetric;
  readonly warn?: number | null;
  readonly critical?: number | null;
  readonly direction?: 'above' | 'below' | null;
}

/** One query of a metric query widget, in the form of POST /metrics/query (docs/14 §4.22). */
export interface MetricWidgetQuery {
  readonly name: string;
  readonly filters?: Readonly<Record<string, readonly string[]>> | null;
  readonly time_aggregation?: 'avg' | 'sum' | 'min' | 'max' | 'last' | null;
  readonly space_aggregation?: 'avg' | 'sum' | 'min' | 'max' | 'count' | null;
  readonly group_by?: readonly string[] | null;
}

export interface MetricQueryOptions {
  readonly queries: readonly MetricWidgetQuery[];
  readonly display?: 'line' | 'area' | 'bars' | null;
}

/** A topology widget: a saved map (UUID) or every device ('all'). */
export interface NetworkTopologyOptions {
  readonly map: string;
  readonly labels?: 'always' | 'auto' | 'never' | null;
  readonly problems_only?: boolean | null;
}

export interface FacilityRoomOptions {
  readonly room: string;
}

export interface FacilityRackOptions {
  readonly racks: readonly string[];
  readonly face?: 'front' | 'rear' | 'both' | null;
}

export const STATUS_GRID_KINDS = ['network_device', 'host', 'database'] as const;
export type StatusGridKind = (typeof STATUS_GRID_KINDS)[number];

/** A status board: one entity kind, filters (lists of values), problems first or by name. */
export interface StatusGridOptions {
  readonly kind: StatusGridKind;
  readonly team?: readonly string[] | null;
  readonly namespace?: readonly string[] | null;
  readonly type?: readonly string[] | null;
  readonly tag?: readonly string[] | null;
  readonly sort?: 'problems_first' | 'name' | null;
}

export interface StatsOptions<S extends StatsList = StatsList> {
  readonly app: AppRef;
  readonly stats: S;
  readonly sort: string;
  readonly limit: number;
}

interface WidgetBase {
  readonly id: string;
  readonly title?: string | null;
  readonly x: number;
  readonly y: number;
  readonly w: number;
  readonly h: number;
}

export type Widget =
  | (WidgetBase & {
      readonly type: 'timeseries';
      readonly options: TimeseriesAppOptions | TimeseriesInstanceOptions;
    })
  | (WidgetBase & { readonly type: 'number'; readonly options: NumberOptions })
  | (WidgetBase & {
      readonly type: 'toplist';
      readonly options: StatsOptions<(typeof TOPLIST_STATS)[number]>;
    })
  | (WidgetBase & { readonly type: 'table'; readonly options: StatsOptions })
  | (WidgetBase & { readonly type: 'xlog'; readonly options: { readonly app: AppRef } })
  | (WidgetBase & { readonly type: 'active'; readonly options: { readonly app: AppRef } })
  | (WidgetBase & {
      readonly type: 'alerts';
      readonly options: { readonly app?: AppRef | null };
    })
  | (WidgetBase & { readonly type: 'note'; readonly options: { readonly text: string } })
  | (WidgetBase & { readonly type: 'metric_query'; readonly options: MetricQueryOptions })
  | (WidgetBase & { readonly type: 'network_topology'; readonly options: NetworkTopologyOptions })
  | (WidgetBase & { readonly type: 'facility_room'; readonly options: FacilityRoomOptions })
  | (WidgetBase & { readonly type: 'facility_rack'; readonly options: FacilityRackOptions })
  | (WidgetBase & { readonly type: 'status_grid'; readonly options: StatusGridOptions });

export interface Definition {
  readonly version: typeof DEFINITION_VERSION;
  readonly variables?: Variables | null;
  readonly widgets: readonly Widget[];
}

/** A grid rectangle (columns and rows). */
export interface Rect {
  readonly x: number;
  readonly y: number;
  readonly w: number;
  readonly h: number;
}

// ---------------------------------------------------------------------------------------------
// Parsing (the server's rules, strict)
// ---------------------------------------------------------------------------------------------

function hasControl(value: string, multiline: boolean): boolean {
  for (const char of value) {
    const code = char.charCodeAt(0);
    if (
      (code < 0x20 || code === 0x7f) &&
      !(multiline && (char === '\n' || char === '\t' || char === '\r'))
    ) {
      return true;
    }
  }
  return false;
}

const PositiveId = z.number().int().min(1).max(2_147_483_647);
const AppRefSchema = z.union([PositiveId, z.literal(APPS_VARIABLE)]);
const InstanceRefSchema = z.union([PositiveId, z.literal(INSTANCE_VARIABLE)]);
const Text = (max: number, multiline = false) =>
  z
    .string()
    .max(max)
    .refine((value) => !hasControl(value, multiline));

const VariablesSchema = z.strictObject({
  apps: z
    .array(PositiveId)
    .max(MAX_VARIABLE_APPS)
    .refine((apps) => new Set(apps).size === apps.length)
    .optional()
    .transform((apps) => apps ?? []),
  env: z
    .string()
    .regex(/^[A-Za-z0-9._-]{1,32}$/)
    .nullish()
    .transform((env) => env ?? null),
  instance: PositiveId.nullish().transform((instance) => instance ?? null),
});

const Distinct = <T extends z.ZodType<string>>(item: T, max: number) =>
  z
    .array(item)
    .min(1)
    .max(max)
    .refine((items) => new Set(items).size === items.length);

const TimeseriesOptions = z.union([
  z.strictObject({
    source: z.literal('app'),
    app: AppRefSchema,
    series: Distinct(z.enum(APP_SERIES_KEYS as [AppSeries, ...AppSeries[]]), MAX_APP_SERIES),
    instance: InstanceRefSchema.nullish(),
  }),
  z.strictObject({
    source: z.literal('instance'),
    instance: InstanceRefSchema,
    metrics: Distinct(
      Text(MAX_METRIC_NAME_CHARS).refine((name) => name.trim() !== ''),
      MAX_INSTANCE_METRICS,
    ),
  }),
]);

const Threshold = z.number().refine(Number.isFinite).nullish();

const NumberOptionsSchema = z
  .strictObject({
    app: AppRefSchema,
    metric: z.enum(NUMBER_METRIC_KEYS as [NumberMetric, ...NumberMetric[]]),
    warn: Threshold,
    critical: Threshold,
    direction: z.enum(['above', 'below']).nullish(),
  })
  .refine(
    (o) =>
      o.warn === null ||
      o.warn === undefined ||
      o.critical === null ||
      o.critical === undefined ||
      (o.direction === 'below' ? o.warn >= o.critical : o.warn <= o.critical),
  );

const TagKey = z.string().regex(/^[a-z_][a-z0-9_]{0,31}$/);

const MetricWidgetQuerySchema = z.strictObject({
  name: z.string().regex(/^[a-z_][a-z0-9_]{0,127}$/),
  filters: z
    .record(
      TagKey,
      z
        .array(Text(256).refine((v) => v !== ''))
        .min(1)
        .max(32),
    )
    .refine((filters) => Object.keys(filters).length <= 20)
    .nullish(),
  time_aggregation: z.enum(['avg', 'sum', 'min', 'max', 'last']).nullish(),
  space_aggregation: z.enum(['avg', 'sum', 'min', 'max', 'count']).nullish(),
  group_by: z
    .array(TagKey)
    .max(4)
    .refine((keys) => new Set(keys).size === keys.length)
    .nullish(),
});

const MetricQueryOptionsSchema = z.strictObject({
  queries: z.array(MetricWidgetQuerySchema).min(1).max(MAX_METRIC_QUERIES),
  display: z.enum(['line', 'area', 'bars']).nullish(),
});

/** A facility object id or a saved map id (lower-case UUID, the server's ids). */
const UuidText = z.string().regex(/^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/);

const NetworkTopologyOptionsSchema = z.strictObject({
  map: z.union([z.literal(ALL_DEVICES_MAP), UuidText]),
  labels: z.enum(['always', 'auto', 'never']).nullish(),
  problems_only: z.boolean().nullish(),
});

const FacilityRackOptionsSchema = z.strictObject({
  racks: z
    .array(UuidText)
    .min(1)
    .max(MAX_WIDGET_RACKS)
    .refine((racks) => new Set(racks).size === racks.length),
  face: z.enum(['front', 'rear', 'both']).nullish(),
});

const GridFilter = z
  .array(Text(MAX_GRID_FILTER_VALUE_CHARS).refine((value) => value.trim() !== ''))
  .max(MAX_GRID_FILTER_VALUES)
  .nullish();

const StatusGridOptionsSchema = z
  .strictObject({
    kind: z.enum(STATUS_GRID_KINDS),
    team: GridFilter,
    namespace: GridFilter,
    type: GridFilter,
    tag: GridFilter,
    sort: z.enum(['problems_first', 'name']).nullish(),
  })
  // The device type filter applies to network devices only (the server refuses it elsewhere).
  .refine((o) => o.kind === 'network_device' || o.type === null || o.type === undefined);

function statsOptions(lists: readonly StatsList[], maxRows: number) {
  return z
    .strictObject({
      app: AppRefSchema,
      stats: z.enum(lists as [StatsList, ...StatsList[]]),
      sort: z.string(),
      limit: z.number().int().min(1).max(maxRows),
    })
    .refine((o) => (statsSorts(o.stats) as readonly string[]).includes(o.sort));
}

const Base = {
  id: z.string().regex(/^[A-Za-z0-9_-]{1,32}$/),
  title: Text(MAX_WIDGET_TITLE_CHARS).nullish(),
  x: z
    .number()
    .int()
    .min(0)
    .max(GRID_COLUMNS - 1),
  y: z.number().int().min(0).max(MAX_ROW),
  w: z.number().int().min(MIN_WIDTH).max(GRID_COLUMNS),
  h: z.number().int().min(MIN_HEIGHT).max(MAX_HEIGHT),
};

/** The base of a view widget: taller (up to VIEW_MAX_HEIGHT rows); its smallest size is refined. */
const ViewBase = {
  ...Base,
  h: z.number().int().min(MIN_HEIGHT).max(VIEW_MAX_HEIGHT),
};

const WidgetSchema = z
  .discriminatedUnion('type', [
    z.strictObject({ ...Base, type: z.literal('timeseries'), options: TimeseriesOptions }),
    z.strictObject({ ...Base, type: z.literal('number'), options: NumberOptionsSchema }),
    z.strictObject({
      ...Base,
      type: z.literal('toplist'),
      options: statsOptions(TOPLIST_STATS, MAX_TOPLIST_ROWS),
    }),
    z.strictObject({
      ...Base,
      type: z.literal('table'),
      options: statsOptions(TABLE_STATS, MAX_TABLE_ROWS),
    }),
    z.strictObject({
      ...Base,
      type: z.literal('xlog'),
      options: z.strictObject({ app: AppRefSchema }),
    }),
    z.strictObject({
      ...Base,
      type: z.literal('active'),
      options: z.strictObject({ app: AppRefSchema }),
    }),
    z.strictObject({
      ...Base,
      type: z.literal('alerts'),
      options: z.strictObject({ app: AppRefSchema.nullish() }),
    }),
    z.strictObject({
      ...Base,
      type: z.literal('note'),
      options: z.strictObject({ text: Text(MAX_NOTE_CHARS, true) }),
    }),
    z.strictObject({
      ...Base,
      type: z.literal('metric_query'),
      options: MetricQueryOptionsSchema,
    }),
    z.strictObject({
      ...ViewBase,
      type: z.literal('network_topology'),
      options: NetworkTopologyOptionsSchema,
    }),
    z.strictObject({
      ...ViewBase,
      type: z.literal('facility_room'),
      options: z.strictObject({ room: UuidText }),
    }),
    z.strictObject({
      ...ViewBase,
      type: z.literal('facility_rack'),
      options: FacilityRackOptionsSchema,
    }),
    z.strictObject({
      ...ViewBase,
      type: z.literal('status_grid'),
      options: StatusGridOptionsSchema,
    }),
  ])
  .refine((widget) => widget.x + widget.w <= GRID_COLUMNS)
  // Other widgets keep 1 to 4 rows; a view widget has its own smallest size (docs/25 §4.1).
  .refine((widget) => {
    const limits = sizeLimits(widget.type);
    return widget.w >= limits.minW && widget.h >= limits.minH && widget.h <= limits.maxH;
  });

const DefinitionSchema = z.strictObject({
  version: z.literal(DEFINITION_VERSION),
  variables: VariablesSchema.nullish(),
  widgets: z
    .array(WidgetSchema)
    .max(MAX_WIDGETS)
    .refine((widgets) => new Set(widgets.map((w) => w.id)).size === widgets.length),
});

/**
 * Parses a definition as the server returns it. Null when it does not follow format 1 (a newer
 * server's definition): the screen then says so instead of guessing.
 */
export function parseDefinition(raw: unknown): Definition | null {
  const result = DefinitionSchema.safeParse(raw);
  return result.success ? (result.data as Definition) : null;
}

/** The variables of a definition (empty when it has none). */
export function definitionVariables(definition: Definition): Variables {
  return definition.variables ?? { apps: [], env: null, instance: null };
}

/** An empty definition. */
export function emptyDefinition(): Definition {
  return {
    version: DEFINITION_VERSION,
    variables: { apps: [], env: null, instance: null },
    widgets: [],
  };
}

/**
 * The definition as the API takes it: optional fields that are unset are left out, so the stored
 * JSON stays minimal and equal for equal dashboards.
 */
export function serializeDefinition(definition: Definition): Record<string, unknown> {
  const variables = definitionVariables(definition);
  return {
    version: DEFINITION_VERSION,
    variables: { apps: [...variables.apps], env: variables.env, instance: variables.instance },
    widgets: definition.widgets.map((widget) => {
      const out: Record<string, unknown> = {
        id: widget.id,
        type: widget.type,
        title: widget.title ?? '',
        x: widget.x,
        y: widget.y,
        w: widget.w,
        h: widget.h,
      };
      const options: Record<string, unknown> = {};
      for (const [key, value] of Object.entries(widget.options)) {
        if (value !== undefined) {
          options[key] = Array.isArray(value) ? [...(value as unknown[])] : value;
        }
      }
      out.options = options;
      return out;
    }),
  };
}

/** A new widget id not used by `widgets`. */
export function newWidgetId(widgets: readonly { readonly id: string }[]): string {
  const used = new Set(widgets.map((widget) => widget.id));
  for (let n = widgets.length + 1; ; n += 1) {
    const id = `w${String(n)}`;
    if (!used.has(id)) {
      return id;
    }
  }
}

/** Default size of a new widget of each type (columns × rows). */
export const DEFAULT_SIZE: Readonly<
  Record<WidgetType, { readonly w: number; readonly h: number }>
> = {
  timeseries: { w: 6, h: 2 },
  number: { w: 3, h: 1 },
  toplist: { w: 4, h: 2 },
  table: { w: 6, h: 2 },
  xlog: { w: 6, h: 3 },
  active: { w: 4, h: 2 },
  alerts: { w: 4, h: 2 },
  note: { w: 4, h: 1 },
  metric_query: { w: 6, h: 2 },
  network_topology: { w: 6, h: 4 },
  facility_room: { w: 6, h: 4 },
  facility_rack: { w: 4, h: 6 },
  status_grid: { w: 6, h: 2 },
};

/** The applications an application reference stands for (the variable's choice or the id). */
export function resolveApps(ref: AppRef | null | undefined, variables: Variables): number[] {
  if (ref === null || ref === undefined) {
    return [];
  }
  return ref === APPS_VARIABLE ? [...variables.apps] : [ref];
}

/** The instance an instance reference stands for, or null when the variable has none. */
export function resolveInstance(
  ref: InstanceRef | null | undefined,
  variables: Variables,
): number | null {
  if (ref === null || ref === undefined) {
    return null;
  }
  return ref === INSTANCE_VARIABLE ? variables.instance : ref;
}
