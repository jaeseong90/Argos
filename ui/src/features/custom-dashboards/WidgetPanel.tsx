// SPDX-License-Identifier: Apache-2.0
//
// The right-hand panel of the dashboard editor (docs/15 §9.14 "위젯 추가"): the widget type and its
// data, chosen from what Argos collects (no query language): application series of the dashboard
// API, instance metric names (`GET /instances/{id}/metrics/names`), statistics lists with their sort
// fields, and the warning and critical thresholds of a number. It adds a new widget or changes the
// selected one. Application, instance and metric names are collected strings (SafeText labels).
import { useId, useState, type ReactNode } from 'react';
import { useTranslation } from 'react-i18next';

import type { App } from '../../api/apps';
import { useInstances, useMetricNames } from '../../api/instances';
import { SafeText } from '../../components/SafeText';
import { Select } from '../../components/Select';
import { hasControlCharacter } from '../../state/urlState';
import { MetricQueryEditor } from '../metrics/MetricQueryEditor';
import { emptySpec, QUERY_LABELS, specProblem } from '../metrics/model';

import {
  ALL_DEVICES_MAP,
  APP_SERIES_KEYS,
  APPS_VARIABLE,
  INSTANCE_VARIABLE,
  MAX_APP_SERIES,
  MAX_GRID_FILTER_VALUE_CHARS,
  MAX_GRID_FILTER_VALUES,
  MAX_METRIC_QUERIES,
  MAX_INSTANCE_METRICS,
  MAX_NOTE_CHARS,
  MAX_TABLE_ROWS,
  MAX_TOPLIST_ROWS,
  MAX_WIDGET_RACKS,
  MAX_WIDGET_TITLE_CHARS,
  NUMBER_METRIC_KEYS,
  NUMBER_METRICS,
  resolveApps,
  resolveInstance,
  statsSorts,
  STATUS_GRID_KINDS,
  TABLE_STATS,
  TOPLIST_STATS,
  WIDGET_TYPES,
  type AppRef,
  type AppSeries,
  type InstanceRef,
  type MetricQueryOptions,
  type NumberMetric,
  type NumberOptions,
  type StatsList,
  type StatsOptions,
  type StatusGridKind,
  type StatusGridOptions,
  type TimeseriesAppOptions,
  type TimeseriesInstanceOptions,
  type Variables,
  type Widget,
  type WidgetType,
} from './definition';
import { RackFields, RoomFields, TopologyFields } from './ViewWidgetFields';
import { specOfWidgetQuery, widgetQueryOfSpec } from './widgets/MetricQueryWidget';

type ContentOf<W> = W extends Widget
  ? { readonly type: W['type']; readonly options: W['options']; readonly title: string }
  : never;

/** A widget without its place and id: what the panel edits. */
export type WidgetContent = ContentOf<Widget>;

/** Problems that keep a widget from being added (keys of dashboards:panel.invalid.*). */
export type ContentProblem =
  'series' | 'metrics' | 'thresholds' | 'metricQuery' | 'room' | 'racks' | 'filters';

/** The content of an existing widget. */
export function contentOf(widget: Widget): WidgetContent {
  return { type: widget.type, options: widget.options, title: widget.title ?? '' } as WidgetContent;
}

/** The content of a new widget of `type`. */
export function defaultContent(type: WidgetType, title = ''): WidgetContent {
  const app = APPS_VARIABLE;
  switch (type) {
    case 'timeseries':
      return { type, title, options: { source: 'app', app, series: ['tps'] } };
    case 'number':
      return { type, title, options: { app, metric: 'tps' } };
    case 'toplist':
      return { type, title, options: { app, stats: 'services', sort: 'p95_ms', limit: 5 } };
    case 'table':
      return { type, title, options: { app, stats: 'services', sort: 'p95_ms', limit: 20 } };
    case 'xlog':
      return { type, title, options: { app } };
    case 'active':
      return { type, title, options: { app } };
    case 'alerts':
      return { type, title, options: { app: null } };
    case 'note':
      return { type, title, options: { text: '' } };
    case 'metric_query':
      return { type, title, options: { queries: [{ name: '' }], display: 'line' } };
    // The view widgets of docs/25 §4.1: every device, or a room and racks still to choose.
    case 'network_topology':
      return { type, title, options: { map: ALL_DEVICES_MAP } };
    case 'facility_room':
      return { type, title, options: { room: '' } };
    case 'facility_rack':
      return { type, title, options: { racks: [], face: 'front' } };
    case 'status_grid':
      return { type, title, options: { kind: 'network_device', sort: 'problems_first' } };
  }
}

/** Whether every value of a status board filter is one the server takes. */
function filtersValid(options: StatusGridOptions): boolean {
  return [options.team, options.namespace, options.type, options.tag].every(
    (values) =>
      values === null ||
      values === undefined ||
      (values.length <= MAX_GRID_FILTER_VALUES &&
        values.every(
          (v) =>
            v.trim() !== '' &&
            Array.from(v).length <= MAX_GRID_FILTER_VALUE_CHARS &&
            // Control characters are refused by the server.
            !hasControlCharacter(v),
        )),
  );
}

/** Why the content cannot be added yet (a key of dashboards:panel.invalid.*), or null. */
export function contentProblem(content: WidgetContent): ContentProblem | null {
  switch (content.type) {
    case 'timeseries': {
      const o = content.options;
      if (o.source === 'app') {
        return o.series.length === 0 ? 'series' : null;
      }
      return o.metrics.length === 0 ? 'metrics' : null;
    }
    case 'number': {
      const { warn, critical, direction } = content.options;
      if (warn === null || warn === undefined || critical === null || critical === undefined) {
        return null;
      }
      return (direction === 'below' ? warn < critical : warn > critical) ? 'thresholds' : null;
    }
    case 'metric_query':
      return content.options.queries.length === 0 ||
        content.options.queries.some((q) => specProblem(specOfWidgetQuery(q)) !== null)
        ? 'metricQuery'
        : null;
    case 'facility_room':
      return content.options.room === '' ? 'room' : null;
    case 'facility_rack': {
      const racks = content.options.racks;
      return racks.length === 0 ||
        racks.length > MAX_WIDGET_RACKS ||
        new Set(racks).size !== racks.length
        ? 'racks'
        : null;
    }
    case 'status_grid':
      return filtersValid(content.options) ? null : 'filters';
    default:
      return null;
  }
}

const SOURCES: readonly ('app' | 'instance')[] = ['app', 'instance'];

/** Icons of the widget types (16px line icons, decorative). */
const TYPE_ICONS: Readonly<Record<WidgetType, string>> = {
  timeseries: 'M4 18l5-6 4 3 7-9',
  number: 'M7 8h3v8M14 8h3l-3 8',
  toplist: 'M4 6h16M4 12h10M4 18h6',
  table: 'M4 5h16v14H4zM4 10h16M10 5v14',
  xlog: 'M4 20h16M7 15h.01M10 10h.01M14 13h.01M17 7h.01',
  active: 'M4 7h10M4 12h14M4 17h7',
  alerts: 'M6 16V11a6 6 0 0 1 12 0v5l2 2H4z',
  note: 'M5 4h14v16H5zM8 9h8M8 13h6',
  metric_query: 'M4 18l4-5 4 2 4-6 4 3M4 6h6',
  network_topology:
    'M6 7a2 2 0 1 0 0-.1M18 7a2 2 0 1 0 0-.1M12 19a2 2 0 1 0 0-.1M8 7h8M7 9l4 8M17 9l-4 8',
  facility_room: 'M4 4h16v16H4zM7 7h3v10H7zM14 7h3v10h-3z',
  facility_rack: 'M7 3h10v18H7zM9 7h6M9 11h6M9 15h6',
  status_grid: 'M4 4h6v6H4zM14 4h6v6h-6zM4 14h6v6H4zM14 14h6v6h-6z',
};

export interface WidgetPanelProps {
  /** The selected widget (change it) or null (add a new one). */
  readonly widget: Widget | null;
  readonly apps: readonly App[];
  readonly variables: Variables;
  /** False when the dashboard already has 50 widgets. */
  readonly canAdd: boolean;
  readonly onAdd: (content: WidgetContent) => void;
  readonly onApply: (id: string, content: WidgetContent) => void;
  readonly onRemove: (id: string) => void;
  readonly onClose: () => void;
}

export function WidgetPanel(props: WidgetPanelProps) {
  // A new form for every widget (and for "add"): no state carried between them.
  return <PanelForm key={props.widget?.id ?? '+new'} {...props} />;
}

function PanelForm({
  widget,
  apps,
  variables,
  canAdd,
  onAdd,
  onApply,
  onRemove,
  onClose,
}: WidgetPanelProps) {
  const { t } = useTranslation(['common', 'dashboards']);
  const ids = useId();
  const [content, setContent] = useState<WidgetContent>(() =>
    widget === null ? defaultContent('timeseries') : contentOf(widget),
  );
  const problem = contentProblem(content);

  return (
    <aside
      className="cdash-panel"
      aria-labelledby={`${ids}-heading`}
      data-testid="cdash-panel"
      data-mode={widget === null ? 'add' : 'edit'}
    >
      <div className="cdash-panel__head">
        <h2 id={`${ids}-heading`} className="cdash-card__title">
          {widget === null ? t('dashboards:panel.addTitle') : t('dashboards:panel.editTitle')}
        </h2>
        {widget === null ? null : (
          <button
            type="button"
            className="cdash-icon-button"
            aria-label={t('dashboards:panel.close')}
            onClick={onClose}
            data-testid="cdash-panel-close"
          >
            <svg width="14" height="14" viewBox="0 0 24 24" aria-hidden="true">
              <path d="M6 6l12 12M18 6L6 18" />
            </svg>
          </button>
        )}
      </div>
      <div className="cdash-types" role="group" aria-label={t('dashboards:panel.type')}>
        {WIDGET_TYPES.map((type) => (
          <button
            key={type}
            type="button"
            className={`cdash-type${content.type === type ? ' cdash-type--on' : ''}`}
            aria-pressed={content.type === type}
            data-testid={`cdash-type-${type}`}
            onClick={() => {
              if (type !== content.type) {
                setContent(defaultContent(type, content.title));
              }
            }}
          >
            <svg width="16" height="16" viewBox="0 0 24 24" aria-hidden="true">
              <path d={TYPE_ICONS[type]} />
            </svg>
            <span>{t(`dashboards:types.${type}`)}</span>
          </button>
        ))}
      </div>
      <div className="cdash-panel__data">
        <h3 className="cdash-panel__section">
          {t('dashboards:panel.data', { type: t(`dashboards:types.${content.type}`) })}
        </h3>
        <label className="cdash-field" htmlFor={`${ids}-title`}>
          <span className="cdash-field__label">{t('dashboards:panel.title')}</span>
          <input
            id={`${ids}-title`}
            className="cdash-input"
            value={content.title}
            maxLength={MAX_WIDGET_TITLE_CHARS}
            placeholder={t('dashboards:panel.titlePlaceholder')}
            data-testid="cdash-panel-title"
            onChange={(event) => {
              setContent({ ...content, title: event.target.value });
            }}
          />
        </label>
        <DataFields
          content={content}
          apps={apps}
          variables={variables}
          onChange={setContent}
          ids={ids}
        />
        <p className="cdash-hint">{t('dashboards:panel.catalogHint')}</p>
        {problem === null ? null : (
          <p className="cdash-field__error" role="alert" data-testid="cdash-panel-problem">
            {t(`dashboards:panel.invalid.${problem}`)}
          </p>
        )}
      </div>
      <div className="cdash-panel__actions">
        {widget === null ? (
          <button
            type="button"
            className="control-button cdash-button-outline"
            disabled={problem !== null || !canAdd}
            data-testid="cdash-panel-add"
            onClick={() => {
              onAdd({ ...content, title: content.title.trim() });
            }}
          >
            {t('dashboards:panel.add')}
          </button>
        ) : (
          <>
            <button
              type="button"
              className="control-button cdash-button-outline"
              disabled={problem !== null}
              data-testid="cdash-panel-apply"
              onClick={() => {
                onApply(widget.id, { ...content, title: content.title.trim() });
              }}
            >
              {t('dashboards:panel.apply')}
            </button>
            <button
              type="button"
              className="control-button cdash-danger"
              data-testid="cdash-panel-remove"
              onClick={() => {
                onRemove(widget.id);
              }}
            >
              {t('dashboards:panel.remove')}
            </button>
          </>
        )}
        {!canAdd && widget === null ? (
          <p className="cdash-muted" role="status">
            {t('dashboards:grid.full')}
          </p>
        ) : null}
      </div>
    </aside>
  );
}

interface DataFieldsProps {
  readonly content: WidgetContent;
  readonly apps: readonly App[];
  readonly variables: Variables;
  readonly onChange: (content: WidgetContent) => void;
  readonly ids: string;
}

function Field({
  label,
  htmlFor,
  children,
}: {
  readonly label: string;
  readonly htmlFor?: string;
  readonly children: ReactNode;
}) {
  return htmlFor === undefined ? (
    <div className="cdash-field">
      <span className="cdash-field__label">{label}</span>
      {children}
    </div>
  ) : (
    <label className="cdash-field" htmlFor={htmlFor}>
      <span className="cdash-field__label">{label}</span>
      {children}
    </label>
  );
}

function DataFields({ content, apps, variables, onChange, ids }: DataFieldsProps) {
  const { t } = useTranslation(['common', 'dashboards']);
  switch (content.type) {
    case 'timeseries': {
      const o = content.options;
      const set = (options: TimeseriesAppOptions | TimeseriesInstanceOptions): void => {
        onChange({ ...content, options });
      };
      return (
        <>
          <Field label={t('dashboards:panel.source')}>
            <div className="segmented" role="radiogroup" aria-label={t('dashboards:panel.source')}>
              {SOURCES.map((source) => (
                <button
                  key={source}
                  type="button"
                  role="radio"
                  aria-checked={o.source === source}
                  className={`segmented__option${o.source === source ? ' segmented__option--checked' : ''}`}
                  data-testid={`cdash-source-${source}`}
                  onClick={() => {
                    if (source === o.source) {
                      return;
                    }
                    set(
                      source === 'app'
                        ? { source: 'app', app: APPS_VARIABLE, series: ['tps'] }
                        : { source: 'instance', instance: INSTANCE_VARIABLE, metrics: [] },
                    );
                  }}
                >
                  {t(`dashboards:panel.sources.${source}`)}
                </button>
              ))}
            </div>
          </Field>
          {o.source === 'app' ? (
            <>
              <AppField
                value={o.app}
                apps={apps}
                onChange={(app) => {
                  set({ ...o, app: app ?? APPS_VARIABLE });
                }}
              />
              <Field label={t('dashboards:panel.series', { max: MAX_APP_SERIES })}>
                <div className="cdash-checks" data-testid="cdash-panel-series">
                  {APP_SERIES_KEYS.map((key) => {
                    const checked = o.series.includes(key);
                    return (
                      <label key={key} className="cdash-check">
                        <input
                          type="checkbox"
                          checked={checked}
                          disabled={!checked && o.series.length >= MAX_APP_SERIES}
                          data-testid={`cdash-series-${key}`}
                          onChange={() => {
                            const series: AppSeries[] = checked
                              ? o.series.filter((one) => one !== key)
                              : [...o.series, key];
                            set({ ...o, series });
                          }}
                        />
                        <span>{t(`dashboards:series.${key}`)}</span>
                      </label>
                    );
                  })}
                </div>
              </Field>
              <InstanceField
                value={o.instance ?? null}
                appId={resolveApps(o.app, variables)[0] ?? null}
                allowAll
                onChange={(instance) => {
                  set({ ...o, instance });
                }}
              />
            </>
          ) : (
            <>
              <InstanceField
                value={o.instance}
                appId={variables.apps[0] ?? null}
                allowAll={false}
                onChange={(instance) => {
                  set({ ...o, instance: instance ?? INSTANCE_VARIABLE, metrics: [] });
                }}
              />
              <MetricsField
                instanceId={resolveInstance(o.instance, variables)}
                value={o.metrics}
                onChange={(metrics) => {
                  set({ ...o, metrics });
                }}
              />
            </>
          )}
        </>
      );
    }
    case 'number': {
      const o = content.options;
      const set = (options: NumberOptions): void => {
        onChange({ ...content, options });
      };
      const unit = NUMBER_METRICS[o.metric];
      const scale = unit === 'ratio' ? 100 : 1;
      // The threshold's unit after the label: ratios are entered in percent.
      const unitSuffix =
        unit === 'ratio' ? ' (%)' : unit === 'ms' ? ' (ms)' : unit === 'rate' ? ' (/s)' : '';
      const threshold = (value: string): number | null => {
        const n = Number.parseFloat(value);
        return value.trim() === '' || !Number.isFinite(n) ? null : n / scale;
      };
      const shown = (value: number | null | undefined): string =>
        value === null || value === undefined ? '' : String(Math.round(value * scale * 1e6) / 1e6);
      return (
        <>
          <AppField
            value={o.app}
            apps={apps}
            onChange={(app) => {
              set({ ...o, app: app ?? APPS_VARIABLE });
            }}
          />
          <Field label={t('dashboards:panel.metric')}>
            <Select<NumberMetric>
              ariaLabel={t('dashboards:panel.metric')}
              width="block"
              value={o.metric}
              data-testid="cdash-panel-metric"
              options={NUMBER_METRIC_KEYS.map((key) => ({
                value: key,
                label: t(`dashboards:series.${key}`),
              }))}
              onChange={(metric) => {
                set({ ...o, metric, warn: null, critical: null });
              }}
            />
          </Field>
          <div className="cdash-field-row">
            <Field label={t('dashboards:panel.warn', { unit: unitSuffix })} htmlFor={`${ids}-warn`}>
              <input
                id={`${ids}-warn`}
                className="cdash-input"
                type="number"
                inputMode="decimal"
                value={shown(o.warn)}
                data-testid="cdash-panel-warn"
                onChange={(event) => {
                  set({ ...o, warn: threshold(event.target.value) });
                }}
              />
            </Field>
            <Field
              label={t('dashboards:panel.critical', { unit: unitSuffix })}
              htmlFor={`${ids}-critical`}
            >
              <input
                id={`${ids}-critical`}
                className="cdash-input"
                type="number"
                inputMode="decimal"
                value={shown(o.critical)}
                data-testid="cdash-panel-critical"
                onChange={(event) => {
                  set({ ...o, critical: threshold(event.target.value) });
                }}
              />
            </Field>
          </div>
          <Field label={t('dashboards:panel.direction')}>
            <Select<'above' | 'below'>
              ariaLabel={t('dashboards:panel.direction')}
              width="block"
              value={o.direction ?? 'above'}
              data-testid="cdash-panel-direction"
              options={[
                { value: 'above', label: t('dashboards:panel.directions.above') },
                { value: 'below', label: t('dashboards:panel.directions.below') },
              ]}
              onChange={(direction) => {
                set({ ...o, direction });
              }}
            />
          </Field>
        </>
      );
    }
    case 'toplist':
    case 'table': {
      const o: StatsOptions = content.options;
      const set = (options: StatsOptions): void => {
        onChange({ ...content, options } as WidgetContent);
      };
      const lists: readonly StatsList[] = content.type === 'toplist' ? TOPLIST_STATS : TABLE_STATS;
      const maxRows = content.type === 'toplist' ? MAX_TOPLIST_ROWS : MAX_TABLE_ROWS;
      return (
        <>
          <AppField
            value={o.app}
            apps={apps}
            onChange={(app) => {
              set({ ...o, app: app ?? APPS_VARIABLE });
            }}
          />
          <Field label={t('dashboards:panel.stats')}>
            <Select<StatsList>
              ariaLabel={t('dashboards:panel.stats')}
              width="block"
              value={o.stats}
              data-testid="cdash-panel-stats"
              options={lists.map((stats) => ({
                value: stats,
                label: t(`dashboards:panel.statsOptions.${stats}`),
              }))}
              onChange={(stats) => {
                const sorts = statsSorts(stats);
                set({
                  ...o,
                  stats,
                  sort: (sorts as readonly string[]).includes(o.sort)
                    ? o.sort
                    : (sorts[0] ?? 'count'),
                });
              }}
            />
          </Field>
          <div className="cdash-field-row">
            <Field label={t('dashboards:panel.sort')}>
              <Select<string>
                ariaLabel={t('dashboards:panel.sort')}
                width="block"
                value={o.sort}
                data-testid="cdash-panel-sort"
                options={statsSorts(o.stats).map((sort) => ({
                  value: sort,
                  label: t(`dashboards:sorts.${sort}`),
                }))}
                onChange={(sort) => {
                  set({ ...o, sort });
                }}
              />
            </Field>
            <Field label={t('dashboards:panel.limit')} htmlFor={`${ids}-limit`}>
              <input
                id={`${ids}-limit`}
                className="cdash-input"
                type="number"
                min={1}
                max={maxRows}
                value={o.limit}
                data-testid="cdash-panel-limit"
                onChange={(event) => {
                  const n = Number.parseInt(event.target.value, 10);
                  set({ ...o, limit: Number.isFinite(n) ? Math.min(maxRows, Math.max(1, n)) : 1 });
                }}
              />
            </Field>
          </div>
        </>
      );
    }
    case 'xlog':
    case 'active':
      return (
        <AppField
          value={content.options.app}
          apps={apps}
          onChange={(app) => {
            onChange({ ...content, options: { app: app ?? APPS_VARIABLE } });
          }}
          help={t('dashboards:panel.oneApp')}
        />
      );
    case 'alerts':
      return (
        <AppField
          value={content.options.app ?? null}
          apps={apps}
          allowAll
          onChange={(app) => {
            onChange({ ...content, options: { app } });
          }}
        />
      );
    case 'note':
      return (
        <Field label={t('dashboards:panel.text')} htmlFor={`${ids}-text`}>
          <textarea
            id={`${ids}-text`}
            className="cdash-input cdash-input--area"
            rows={5}
            maxLength={MAX_NOTE_CHARS}
            value={content.options.text}
            data-testid="cdash-panel-text"
            onChange={(event) => {
              onChange({ ...content, options: { text: event.target.value } });
            }}
          />
          <span className="cdash-muted">{t('dashboards:panel.textHint')}</span>
        </Field>
      );
    case 'metric_query': {
      const o = content.options;
      const set = (options: MetricQueryOptions): void => {
        onChange({ ...content, options });
      };
      return (
        <>
          {o.queries.map((q, index) => (
            <MetricQueryEditor
              // Queries have no id: the position is the key (a removed query re-renders the rest).
              key={`${String(index)}:${String(o.queries.length)}`}
              spec={specOfWidgetQuery(q)}
              label={QUERY_LABELS[index]}
              data-testid={`cdash-panel-metric-${String(index)}`}
              onChange={(spec) => {
                set({
                  ...o,
                  queries: o.queries.map((old, i) => (i === index ? widgetQueryOfSpec(spec) : old)),
                });
              }}
              {...(o.queries.length > 1
                ? {
                    onRemove: () => {
                      set({ ...o, queries: o.queries.filter((_, i) => i !== index) });
                    },
                  }
                : {})}
            />
          ))}
          <button
            type="button"
            className="control-button cdash-button-outline"
            disabled={o.queries.length >= MAX_METRIC_QUERIES}
            data-testid="cdash-panel-metric-add"
            onClick={() => {
              set({ ...o, queries: [...o.queries, widgetQueryOfSpec(emptySpec())] });
            }}
          >
            {t('dashboards:panel.addMetricQuery', { max: MAX_METRIC_QUERIES })}
          </button>
          <Field label={t('dashboards:panel.display')}>
            <Select<'line' | 'area' | 'bars'>
              ariaLabel={t('dashboards:panel.display')}
              value={o.display ?? 'line'}
              options={(['line', 'area', 'bars'] as const).map((d) => ({
                value: d,
                label: t(`dashboards:display.${d}`),
              }))}
              width="sm"
              data-testid="cdash-panel-metric-display"
              onChange={(display) => {
                set({ ...o, display });
              }}
            />
          </Field>
        </>
      );
    }
    case 'network_topology':
      return (
        <TopologyFields
          options={content.options}
          ids={ids}
          onChange={(options) => {
            onChange({ ...content, options });
          }}
        />
      );
    case 'facility_room':
      return (
        <RoomFields
          options={content.options}
          onChange={(options) => {
            onChange({ ...content, options });
          }}
        />
      );
    case 'facility_rack':
      return (
        <RackFields
          options={content.options}
          onChange={(options) => {
            onChange({ ...content, options });
          }}
        />
      );
    case 'status_grid': {
      const o = content.options;
      const set = (options: StatusGridOptions): void => {
        onChange({ ...content, options });
      };
      const lists = [
        ['team', o.team],
        ['namespace', o.namespace],
        ['type', o.type],
        ['tag', o.tag],
      ] as const;
      return (
        <>
          <Field label={t('dashboards:panel.view.kind')}>
            <Select<StatusGridKind>
              ariaLabel={t('dashboards:panel.view.kind')}
              value={o.kind}
              options={STATUS_GRID_KINDS.map((kind) => ({
                value: kind,
                label: t(`dashboards:panel.view.kinds.${kind}`),
                'data-testid': `cdash-panel-grid-kind-${kind}`,
              }))}
              width="md"
              data-testid="cdash-panel-grid-kind"
              onChange={(kind) => {
                // The device type filter only applies to network devices.
                set({ ...o, kind, type: kind === 'network_device' ? o.type : null });
              }}
            />
          </Field>
          {lists
            .filter(([key]) => key !== 'type' || o.kind === 'network_device')
            .map(([key, values]) => (
              <ListField
                key={key}
                id={`${ids}-grid-${key}`}
                label={t(GRID_FILTER_LABELS[key])}
                values={values ?? []}
                data-testid={`cdash-panel-grid-${key}`}
                onChange={(next) => {
                  set({ ...o, [key]: next.length === 0 ? null : next });
                }}
              />
            ))}
          <span className="cdash-muted">
            {t('dashboards:panel.view.filterHint', { max: MAX_GRID_FILTER_VALUES })}
          </span>
          <Field label={t('dashboards:panel.view.gridSort')}>
            <Select<'problems_first' | 'name'>
              ariaLabel={t('dashboards:panel.view.gridSort')}
              value={o.sort ?? 'problems_first'}
              options={(['problems_first', 'name'] as const).map((sort) => ({
                value: sort,
                label: t(`dashboards:panel.view.gridSorts.${sort}`),
              }))}
              width="sm"
              data-testid="cdash-panel-grid-sort"
              onChange={(sort) => {
                set({ ...o, sort });
              }}
            />
          </Field>
        </>
      );
    }
    default:
      return null;
  }
}

const GRID_FILTER_LABELS = {
  team: 'dashboards:panel.view.team',
  namespace: 'dashboards:panel.view.namespace',
  type: 'dashboards:panel.view.deviceType',
  tag: 'dashboards:panel.view.tag',
} as const;

/**
 * A list of values typed comma-separated (status board filters): the text stays as typed, the
 * values are its parts without blanks and repeats.
 */
function ListField({
  id,
  label,
  values,
  onChange,
  'data-testid': testId,
}: {
  readonly id: string;
  readonly label: string;
  readonly values: readonly string[];
  readonly onChange: (values: string[]) => void;
  readonly 'data-testid': string;
}) {
  const [text, setText] = useState(() => values.join(', '));
  return (
    <Field label={label} htmlFor={id}>
      <input
        id={id}
        type="text"
        className="cdash-input"
        value={text}
        data-testid={testId}
        onChange={(event) => {
          setText(event.target.value);
          onChange(splitValues(event.target.value));
        }}
      />
    </Field>
  );
}

/** "a, b ,, a" → ["a", "b"]. */
export function splitValues(text: string): string[] {
  const out: string[] = [];
  for (const part of text.split(',')) {
    const value = part.trim();
    if (value !== '' && !out.includes(value)) {
      out.push(value);
    }
  }
  return out;
}

const ALL = '';

/** The option label of an application: name and environment, collected strings as text. */
function appOptionLabel(app: App): ReactNode {
  return (
    <span className="cdash-app-option">
      <SafeText value={app.name} />
      <span className="cdash-muted">
        <SafeText value={app.env} />
      </span>
    </span>
  );
}

function AppField({
  value,
  apps,
  allowAll = false,
  help,
  onChange,
}: {
  readonly value: AppRef | null;
  readonly apps: readonly App[];
  readonly allowAll?: boolean;
  readonly help?: string;
  readonly onChange: (app: AppRef | null) => void;
}) {
  const { t } = useTranslation(['common', 'dashboards']);
  const known =
    value === null || value === APPS_VARIABLE || apps.some((app) => app.app_id === value);
  return (
    <Field label={t('dashboards:panel.app')}>
      <Select<string>
        ariaLabel={t('dashboards:panel.app')}
        width="block"
        searchable
        value={value === null ? ALL : String(value)}
        data-testid="cdash-panel-app"
        options={[
          ...(allowAll ? [{ value: ALL, label: t('dashboards:panel.allApps') }] : []),
          { value: APPS_VARIABLE, label: t('dashboards:panel.appVariable') },
          ...(known
            ? []
            : [{ value: String(value), label: t('dashboards:widget.unknownApp', { id: value }) }]),
          ...apps.map((app) => ({
            value: String(app.app_id),
            label: appOptionLabel(app),
            search: `${app.name} ${app.env}`.toLowerCase(),
          })),
        ]}
        onChange={(next) => {
          onChange(next === ALL ? null : next === APPS_VARIABLE ? APPS_VARIABLE : Number(next));
        }}
      />
      {help === undefined ? null : <span className="cdash-muted">{help}</span>}
    </Field>
  );
}

function InstanceField({
  value,
  appId,
  allowAll,
  onChange,
}: {
  readonly value: InstanceRef | null;
  readonly appId: number | null;
  readonly allowAll: boolean;
  readonly onChange: (instance: InstanceRef | null) => void;
}) {
  const { t } = useTranslation(['common', 'dashboards']);
  const instances = useInstances(appId);
  const list = instances.data?.data ?? [];
  const known =
    value === null || value === INSTANCE_VARIABLE || list.some((one) => one.instance_id === value);
  return (
    <Field label={t('dashboards:panel.instance')}>
      <Select<string>
        ariaLabel={t('dashboards:panel.instance')}
        width="block"
        searchable
        value={value === null ? ALL : String(value)}
        data-testid="cdash-panel-instance"
        options={[
          ...(allowAll ? [{ value: ALL, label: t('dashboards:panel.allInstances') }] : []),
          { value: INSTANCE_VARIABLE, label: t('dashboards:panel.instanceVariable') },
          ...(known
            ? []
            : [{ value: String(value), label: t('dashboards:panel.instanceId', { id: value }) }]),
          ...list.map((instance) => ({
            value: String(instance.instance_id),
            label: <SafeText value={instance.name} />,
            search: instance.name.toLowerCase(),
          })),
        ]}
        onChange={(next) => {
          onChange(
            next === ALL ? null : next === INSTANCE_VARIABLE ? INSTANCE_VARIABLE : Number(next),
          );
        }}
      />
    </Field>
  );
}

function MetricsField({
  instanceId,
  value,
  onChange,
}: {
  readonly instanceId: number | null;
  readonly value: readonly string[];
  readonly onChange: (metrics: string[]) => void;
}) {
  const { t } = useTranslation(['common', 'dashboards']);
  const ids = useId();
  const [search, setSearch] = useState('');
  const names = useMetricNames(instanceId);
  const label = t('dashboards:panel.metrics', { max: MAX_INSTANCE_METRICS });
  if (instanceId === null) {
    return (
      <Field label={label}>
        <span className="cdash-muted">{t('dashboards:panel.metricsNeedInstance')}</span>
      </Field>
    );
  }
  if (names.data === undefined) {
    return (
      <Field label={label}>
        <span className="cdash-muted">
          {names.isError
            ? t('dashboards:panel.metricsEmpty')
            : t('dashboards:panel.metricsLoading')}
        </span>
      </Field>
    );
  }
  const needle = search.trim().toLowerCase();
  const all = names.data.data;
  const shown = all.filter(
    (metric) =>
      value.includes(metric.name) || needle === '' || metric.name.toLowerCase().includes(needle),
  );
  const full = value.length >= MAX_INSTANCE_METRICS;
  return (
    <Field label={label}>
      {all.length === 0 ? (
        <span className="cdash-muted">{t('dashboards:panel.metricsEmpty')}</span>
      ) : (
        <>
          <input
            type="search"
            className="cdash-input"
            value={search}
            aria-label={t('dashboards:panel.metricsSearch')}
            placeholder={t('dashboards:panel.metricsSearch')}
            onChange={(event) => {
              setSearch(event.target.value);
            }}
          />
          <ul className="cdash-checks" data-testid="cdash-panel-metrics">
            {shown.map((metric, index) => {
              const name = metric.name.slice();
              const checked = value.includes(name);
              const id = `${ids}-${String(index)}`;
              return (
                <li key={name} className="cdash-check">
                  <input
                    id={id}
                    type="checkbox"
                    checked={checked}
                    disabled={!checked && full}
                    onChange={() => {
                      onChange(checked ? value.filter((one) => one !== name) : [...value, name]);
                    }}
                  />
                  <label htmlFor={id}>
                    <SafeText value={metric.name} mono />
                  </label>
                </li>
              );
            })}
            {shown.length === 0 ? (
              <li className="cdash-muted">{t('dashboards:panel.metricsNone')}</li>
            ) : null}
          </ul>
        </>
      )}
    </Field>
  );
}
