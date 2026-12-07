// SPDX-License-Identifier: Apache-2.0
//
// The editor of one metric query (docs/15 §9.21, ADR-0011 C-295 (2)), used by the metrics explorer
// and the dashboard's metric query widget: the metric (a name prefix narrows the server's list,
// then a searchable select), filters (a tag or label key and one of its values, as removable
// chips), the time and space aggregations (a counter offers sum and avg only) and group-by keys.
// Keys and values come from the server's lists of what the caller may see; every collected string
// (names, keys, values) reaches the DOM through SafeText.
import { useId, useState } from 'react';
import { useTranslation } from 'react-i18next';

import {
  COUNTER_TIME_AGGREGATIONS,
  MAX_FILTER_KEYS,
  MAX_GROUP_BY,
  SPACE_AGGREGATIONS,
  TIME_AGGREGATIONS,
  useCatalogNames,
  useTagKeys,
  useTagValues,
  type SpaceAggregation,
  type TimeAggregation,
} from '../../api/metrics';
import { SafeText } from '../../components/SafeText';
import { Select, type SelectOption } from '../../components/Select';

import { isReservedKey, withFilter, withoutFilter, type MetricQuerySpec } from './model';

export interface MetricQueryEditorProps {
  readonly spec: MetricQuerySpec;
  readonly onChange: (spec: MetricQuerySpec) => void;
  /** Removes the query (absent: the query cannot be removed). */
  readonly onRemove?: () => void;
  /** Short name of the query in the explorer (a, b, c, d). */
  readonly label?: string;
  readonly 'data-testid'?: string;
}

/** The kind of the chosen metric, from the name list (null while unknown). */
function useKindOf(name: string): string | null {
  const names = useCatalogNames(name);
  return names.data?.data.find((n) => n.name === name)?.kind ?? null;
}

export function MetricQueryEditor({
  spec,
  onChange,
  onRemove,
  label,
  'data-testid': testId = 'metric-query-editor',
}: MetricQueryEditorProps) {
  const { t } = useTranslation(['common', 'metrics']);
  const ids = useId();
  const [prefix, setPrefix] = useState('');
  const names = useCatalogNames(prefix.trim().toLowerCase());
  const tagKeys = useTagKeys(spec.name === '' ? null : spec.name);
  const kind = useKindOf(spec.name);
  const [filterKey, setFilterKey] = useState<string | null>(null);
  const values = useTagValues(spec.name === '' ? null : spec.name, filterKey, '');
  const [groupKey, setGroupKey] = useState<string | null>(null);

  const nameOptions: SelectOption<string>[] = (names.data?.data ?? []).map((n) => ({
    value: n.name,
    label: (
      <span className="metrics-option">
        <SafeText value={n.name} mono />
        <span className="metrics-option__meta">
          {t(`metrics:kind.${n.kind === 'counter' ? 'counter' : 'gauge'}`)} ·{' '}
          {t(`metrics:entityKind.${entityKindKey(n.entity_kind)}`)} ·{' '}
          {t('metrics:editor.seriesCount', { count: n.series_count })}
        </span>
      </span>
    ),
    search: n.name,
  }));
  if (spec.name !== '' && !nameOptions.some((o) => o.value === spec.name)) {
    nameOptions.unshift({
      value: spec.name,
      label: <SafeText value={spec.name} mono />,
      search: spec.name,
    });
  }
  const keyOptions: SelectOption<string>[] = (tagKeys.data?.data ?? []).map((k) => ({
    value: k.key,
    label: (
      <span className="metrics-option">
        <SafeText value={k.key} mono />
        <span className="metrics-option__meta">
          {k.reserved ? t('metrics:editor.entityTag') : t('metrics:editor.label')}
        </span>
      </span>
    ),
    search: k.key,
  }));
  const valueOptions: SelectOption<string>[] = (values.data?.data ?? [])
    .filter((v) => filterKey === null || !(spec.filters[filterKey] ?? []).includes(v))
    .map((v) => ({ value: v, label: <SafeText value={v} mono />, search: v.toLowerCase() }));
  const groupOptions = keyOptions.filter((o) => !spec.groupBy.includes(o.value));
  const timeChoices: readonly TimeAggregation[] =
    kind === 'counter' ? COUNTER_TIME_AGGREGATIONS : TIME_AGGREGATIONS;
  const filterEntries = Object.entries(spec.filters);
  const filterKeysFull = filterEntries.length >= MAX_FILTER_KEYS;

  return (
    <section
      className="metrics-editor"
      data-testid={testId}
      aria-label={
        label === undefined ? t('metrics:editor.query') : t('metrics:editor.queryNamed', { label })
      }
    >
      <div className="metrics-editor__row">
        {label === undefined ? null : (
          <span className="metrics-editor__label" aria-hidden="true">
            {label}
          </span>
        )}
        <label className="metrics-field" htmlFor={`${ids}-prefix`}>
          <span className="metrics-field__label">{t('metrics:editor.metric')}</span>
          <input
            id={`${ids}-prefix`}
            className="metrics-input metrics-field__prefix"
            value={prefix}
            maxLength={128}
            placeholder={t('metrics:editor.prefixPlaceholder')}
            data-testid={`${testId}-prefix`}
            onChange={(event) => {
              setPrefix(event.target.value);
            }}
          />
        </label>
        <Select<string>
          ariaLabel={t('metrics:editor.metric')}
          value={spec.name === '' ? null : spec.name}
          options={nameOptions}
          searchable
          width="lg"
          placeholder={
            names.isError
              ? t('metrics:editor.namesFailed')
              : names.isPending
                ? t('metrics:editor.loadingNames')
                : nameOptions.length === 0
                  ? t('metrics:editor.noNames')
                  : t('metrics:editor.pickMetric')
          }
          data-testid={`${testId}-name`}
          onChange={(name) => {
            if (name !== spec.name) {
              setFilterKey(null);
              setGroupKey(null);
              onChange({ ...spec, name, filters: {}, groupBy: [] });
            }
          }}
        />
        {names.data?.meta.truncated === true ? (
          <span className="metrics-muted" data-testid={`${testId}-names-truncated`}>
            {t('metrics:editor.namesTruncated')}
          </span>
        ) : null}
        <Select<TimeAggregation>
          ariaLabel={t('metrics:editor.timeAggregation')}
          value={timeChoices.includes(spec.time) ? spec.time : 'sum'}
          options={timeChoices.map((a) => ({ value: a, label: t(`metrics:time.${a}`) }))}
          width="sm"
          data-testid={`${testId}-time`}
          onChange={(time) => {
            onChange({ ...spec, time });
          }}
        />
        <Select<SpaceAggregation>
          ariaLabel={t('metrics:editor.spaceAggregation')}
          value={spec.space}
          options={SPACE_AGGREGATIONS.map((a) => ({ value: a, label: t(`metrics:space.${a}`) }))}
          width="sm"
          data-testid={`${testId}-space`}
          onChange={(space) => {
            onChange({ ...spec, space });
          }}
        />
        {onRemove === undefined ? null : (
          <button
            type="button"
            className="control-button control-button--dense"
            data-testid={`${testId}-remove`}
            onClick={onRemove}
          >
            {t('metrics:editor.remove')}
          </button>
        )}
      </div>

      <div className="metrics-editor__row" data-testid={`${testId}-filters`}>
        <span className="metrics-field__label">{t('metrics:editor.filters')}</span>
        {filterEntries.length === 0 ? (
          <span className="metrics-muted">{t('metrics:editor.noFilters')}</span>
        ) : (
          filterEntries.flatMap(([key, vals]) =>
            vals.map((value) => (
              <span
                key={`${key}=${value}`}
                className="metrics-chip"
                data-testid={`${testId}-filter-chip`}
              >
                <SafeText value={key} mono />
                <span aria-hidden="true">:</span>
                <SafeText value={value} mono />
                <button
                  type="button"
                  className="metrics-chip__remove"
                  aria-label={t('metrics:editor.removeFilter')}
                  onClick={() => {
                    onChange(withoutFilter(spec, key, value));
                  }}
                >
                  ×
                </button>
              </span>
            )),
          )
        )}
        <Select<string>
          ariaLabel={t('metrics:editor.filterKey')}
          value={filterKey}
          options={keyOptions}
          searchable
          width="md"
          disabled={spec.name === '' || filterKeysFull}
          placeholder={
            tagKeys.isError ? t('metrics:editor.keysFailed') : t('metrics:editor.filterKey')
          }
          data-testid={`${testId}-filter-key`}
          onChange={setFilterKey}
        />
        <Select<string>
          ariaLabel={t('metrics:editor.filterValue')}
          value={null}
          options={valueOptions}
          searchable
          width="md"
          disabled={filterKey === null}
          placeholder={
            values.isError
              ? t('metrics:editor.valuesFailed')
              : filterKey !== null && values.isSuccess && valueOptions.length === 0
                ? t('metrics:editor.noValues')
                : t('metrics:editor.filterValue')
          }
          data-testid={`${testId}-filter-value`}
          onChange={(value) => {
            if (filterKey !== null) {
              onChange(withFilter(spec, filterKey, value));
            }
          }}
        />
        {values.data?.meta.truncated === true ? (
          <span className="metrics-muted">{t('metrics:editor.valuesTruncated')}</span>
        ) : null}
      </div>

      <div className="metrics-editor__row" data-testid={`${testId}-group-by`}>
        <span className="metrics-field__label">{t('metrics:editor.groupBy')}</span>
        {spec.groupBy.length === 0 ? (
          <span className="metrics-muted">{t('metrics:editor.noGroupBy')}</span>
        ) : (
          spec.groupBy.map((key) => (
            <span key={key} className="metrics-chip" data-testid={`${testId}-group-chip`}>
              <SafeText value={key} mono />
              {isReservedKey(key) ? (
                <span className="metrics-option__meta">{t('metrics:editor.entityTag')}</span>
              ) : null}
              <button
                type="button"
                className="metrics-chip__remove"
                aria-label={t('metrics:editor.removeGroup')}
                onClick={() => {
                  onChange({ ...spec, groupBy: spec.groupBy.filter((k) => k !== key) });
                }}
              >
                ×
              </button>
            </span>
          ))
        )}
        <Select<string>
          ariaLabel={t('metrics:editor.addGroup')}
          value={groupKey}
          options={groupOptions}
          searchable
          width="md"
          disabled={spec.name === '' || spec.groupBy.length >= MAX_GROUP_BY}
          placeholder={
            spec.groupBy.length >= MAX_GROUP_BY
              ? t('metrics:editor.groupByFull', { max: MAX_GROUP_BY })
              : t('metrics:editor.addGroup')
          }
          data-testid={`${testId}-group-key`}
          onChange={(key) => {
            setGroupKey(null);
            if (!spec.groupBy.includes(key) && spec.groupBy.length < MAX_GROUP_BY) {
              onChange({ ...spec, groupBy: [...spec.groupBy, key] });
            }
          }}
        />
      </div>
    </section>
  );
}

/** The i18n key of an entity kind (unknown kinds read as "entity"). */
function entityKindKey(kind: string): 'service' | 'instance' | 'host' | 'database' | 'entity' {
  return kind === 'service' || kind === 'instance' || kind === 'host' || kind === 'database'
    ? kind
    : 'entity';
}
