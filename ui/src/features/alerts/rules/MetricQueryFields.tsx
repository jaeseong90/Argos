// SPDX-License-Identifier: Apache-2.0
//
// The metric query of a `metric_query` rule (ADR-0011 C-295 (3), docs/15 §9.9): the metric name
// with suggestions from the metric catalog (`GET /metrics/names`, with its kind, unit and series
// count), filters (a tag or label key with its accepted values, key and value suggestions from
// `/tag-keys` and `/tag-values`), the time aggregation over the window, the space aggregation
// across the series of a group and the group-by keys (one alert per group). Typed keys and values
// that the catalog does not list are accepted (a metric may not report yet); the hint says so.
// Suggestions are collected text and render through SafeText; the catalog failing only hides the
// suggestions (the rule can still be saved). Every control carries `alert-rule-field-<field>`.
import { useQuery } from '@tanstack/react-query';
import { useEffect, useId, useState, type KeyboardEvent, type ReactNode } from 'react';
import { useTranslation } from 'react-i18next';

import {
  alertMetricCatalogKeys,
  listCatalogMetrics,
  listCatalogTagKeys,
  listCatalogTagValues,
  type CatalogMetric,
} from '../../../api/alertMetricCatalog';
import { untrusted, type Untrusted } from '../../../api/untrusted';
import { SafeText } from '../../../components/SafeText';

import { useRuleLabels } from './labels';
import {
  METRIC_NAME,
  RESERVED_TAG_KEYS,
  RULE_LIMITS,
  SPACE_AGGREGATIONS,
  TAG_KEY,
  TIME_AGGREGATIONS,
  type FieldErrors,
  type QueryFilterRow,
  type RuleField,
  type RuleForm,
  type SpaceAggregation,
  type TimeAggregation,
} from './ruleForm';

/** Wait after typing before a catalog request. */
const SUGGEST_DEBOUNCE_MS = 300;
/** Suggestions listed under an input. */
const SUGGESTIONS_SHOWN = 10;

/** One suggestion: a collected name, key or value (rendered through SafeText only). */
export interface Suggestion {
  readonly value: Untrusted;
}

function suggestionsOf(values: readonly Untrusted[] | undefined): readonly Suggestion[] {
  return (values ?? []).map((value) => ({ value }));
}

export interface MetricQueryFieldsProps {
  readonly form: RuleForm;
  readonly onChange: (patch: Partial<RuleForm>) => void;
  readonly errors: FieldErrors;
  /** The "differs from the template" dot of a field, or null. */
  readonly diffDot: (field: RuleField) => ReactNode;
}

function useDebounced(value: string, ms: number): string {
  const [debounced, setDebounced] = useState(value);
  useEffect(() => {
    const timer = setTimeout(() => {
      setDebounced(value);
    }, ms);
    return () => {
      clearTimeout(timer);
    };
  }, [value, ms]);
  return debounced;
}

interface QueryFieldProps {
  readonly field: RuleField;
  readonly label: string;
  readonly errors: FieldErrors;
  readonly hint?: ReactNode;
  readonly htmlFor?: string;
  readonly dot: ReactNode;
  readonly wide?: boolean;
  readonly children: ReactNode;
}

/** Label, control, then the error (or the hint), as the editor's other fields. */
function QueryField({ field, label, errors, hint, htmlFor, dot, wide, children }: QueryFieldProps) {
  const labels = useRuleLabels();
  const error = errors[field];
  return (
    <div
      className={`alert-rule-field${error === undefined ? '' : ' alert-rule-field--error'}${
        wide === true ? ' alert-rule-field--wide' : ''
      }`}
      data-field={field}
    >
      {htmlFor === undefined ? (
        <span className="alert-rule-field__label">
          {label}
          {dot}
        </span>
      ) : (
        <label className="alert-rule-field__label" htmlFor={htmlFor}>
          {label}
          {dot}
        </label>
      )}
      <div className="alert-rule-field__control">{children}</div>
      {error === undefined ? (
        hint === undefined ? null : (
          <p className="alert-rule-field__hint">{hint}</p>
        )
      ) : (
        <p
          className="alert-rule-field__error"
          role="alert"
          data-testid={`alert-rule-error-${field}`}
        >
          {labels.error(error)}
        </p>
      )}
    </div>
  );
}

interface SuggestInputProps {
  readonly id?: string;
  readonly value: string;
  readonly onChange: (value: string) => void;
  /** A suggestion chosen (click), or Enter on the typed text. */
  readonly onPick?: (value: string) => void;
  readonly suggestions: readonly Suggestion[];
  readonly ariaLabel?: string;
  readonly placeholder?: string;
  readonly disabled?: boolean;
  readonly maxLength?: number;
  readonly 'data-testid': string;
}

/**
 * A text input with a list of suggestions under it while focused (buttons, collected text through
 * SafeText): a click picks one; the typed text is kept as typed.
 */
function SuggestInput({
  id,
  value,
  onChange,
  onPick,
  suggestions,
  ariaLabel,
  placeholder,
  disabled = false,
  maxLength,
  'data-testid': testId,
}: SuggestInputProps) {
  const [open, setOpen] = useState(false);
  const typed = value.trim().toLowerCase();
  const shown = suggestions
    .filter((s) => s.value !== value && (typed === '' || s.value.toLowerCase().includes(typed)))
    .slice(0, SUGGESTIONS_SHOWN);
  const onKeyDown = (event: KeyboardEvent<HTMLInputElement>): void => {
    if (event.key === 'Enter' && onPick !== undefined) {
      event.preventDefault();
      if (value.trim() !== '') {
        onPick(value.trim());
      }
    } else if (event.key === 'Escape') {
      setOpen(false);
    }
  };
  return (
    <span className="alert-rule-suggest">
      <input
        id={id}
        className="alert-rule-input"
        value={value}
        disabled={disabled}
        maxLength={maxLength}
        placeholder={placeholder}
        aria-label={ariaLabel}
        autoComplete="off"
        data-testid={testId}
        onChange={(event) => {
          onChange(event.target.value);
          setOpen(true);
        }}
        onFocus={() => {
          setOpen(true);
        }}
        onBlur={() => {
          setOpen(false);
        }}
        onKeyDown={onKeyDown}
      />
      {open && !disabled && shown.length > 0 ? (
        <ul className="alert-rule-suggest__list" data-testid={`${testId}-suggestions`}>
          {shown.map((s) => (
            <li key={s.value}>
              <button
                type="button"
                className="alert-rule-suggest__item"
                data-testid={`${testId}-suggestion`}
                // Keep the input focused until the click lands.
                onMouseDown={(event) => {
                  event.preventDefault();
                }}
                onClick={() => {
                  setOpen(false);
                  if (onPick === undefined) {
                    onChange(s.value);
                  } else {
                    onPick(s.value);
                  }
                }}
              >
                <SafeText value={s.value} />
              </button>
            </li>
          ))}
        </ul>
      ) : null}
    </span>
  );
}

interface TokenInputProps {
  readonly values: readonly string[];
  readonly onChange: (values: string[]) => void;
  readonly suggestions: readonly Suggestion[];
  readonly max: number;
  readonly maxLength: number;
  /** Whether a typed value may be added (shape check). */
  readonly accept: (value: string) => boolean;
  readonly ariaLabel: string;
  readonly placeholder: string;
  readonly 'data-testid': string;
}

/** Chosen values as removable chips, and an input that adds one (Enter or a suggestion). */
function TokenInput({
  values,
  onChange,
  suggestions,
  max,
  maxLength,
  accept,
  ariaLabel,
  placeholder,
  'data-testid': testId,
}: TokenInputProps) {
  const { t } = useTranslation(['common', 'alerts']);
  const [draft, setDraft] = useState('');
  const add = (value: string): void => {
    if (values.length >= max || values.includes(value) || !accept(value)) {
      return;
    }
    onChange([...values, value]);
    setDraft('');
  };
  return (
    <div className="alert-rule-tokens" data-testid={testId}>
      {values.length === 0 ? null : (
        <ul className="alert-rule-tokens__chips">
          {values.map((value) => (
            <li
              key={value}
              className="alert-rule-token"
              data-testid={`${testId}-chip`}
              data-value={value}
            >
              <SafeText value={untrusted(value)} className="alert-rule-token__text" />
              <button
                type="button"
                className="alert-rule-token__remove"
                aria-label={t('alerts:rules.query.remove')}
                onClick={() => {
                  onChange(values.filter((other) => other !== value));
                }}
              >
                ×
              </button>
            </li>
          ))}
        </ul>
      )}
      <SuggestInput
        value={draft}
        onChange={setDraft}
        onPick={add}
        suggestions={suggestions.filter((s) => !values.includes(s.value))}
        ariaLabel={ariaLabel}
        placeholder={placeholder}
        maxLength={maxLength}
        disabled={values.length >= max}
        data-testid={`${testId}-input`}
      />
    </div>
  );
}

interface FilterRowProps {
  readonly index: number;
  readonly row: QueryFilterRow;
  readonly metric: string;
  readonly keys: readonly Suggestion[];
  readonly onChange: (row: QueryFilterRow) => void;
  readonly onRemove: () => void;
}

/** One filter: a key (suggested from the metric's keys) and its values (suggested per key). */
function FilterRow({ index, row, metric, keys, onChange, onRemove }: FilterRowProps) {
  const { t } = useTranslation(['common', 'alerts']);
  const key = row.key.trim();
  const valuesQuery = useQuery({
    queryKey: alertMetricCatalogKeys.tagValues(metric, key, ''),
    queryFn: ({ signal }) => listCatalogTagValues(metric, key, '', signal),
    enabled: METRIC_NAME.test(metric) && TAG_KEY.test(key),
    staleTime: 60_000,
    retry: false,
  });
  return (
    <div
      className="alert-rule-row alert-rule-query-filter"
      data-testid="alert-rule-query-filter"
      data-index={index}
    >
      <SuggestInput
        value={row.key}
        onChange={(value) => {
          onChange({ ...row, key: value });
        }}
        suggestions={keys}
        ariaLabel={t('alerts:rules.query.filterKey')}
        placeholder={t('alerts:rules.query.filterKey')}
        maxLength={32}
        data-testid="alert-rule-query-filter-key"
      />
      <span className="alert-rule-query-filter__op" aria-hidden="true">
        =
      </span>
      <TokenInput
        values={row.values}
        onChange={(values) => {
          onChange({ ...row, values });
        }}
        suggestions={suggestionsOf(valuesQuery.data)}
        max={RULE_LIMITS.queryFilterValues}
        maxLength={RULE_LIMITS.queryValueChars}
        accept={(value) => value.length <= RULE_LIMITS.queryValueChars}
        ariaLabel={t('alerts:rules.query.filterValues')}
        placeholder={t('alerts:rules.query.filterValuesPlaceholder')}
        data-testid="alert-rule-query-filter-values"
      />
      <button
        type="button"
        className="control-button"
        data-testid="alert-rule-query-filter-remove"
        onClick={onRemove}
      >
        {t('alerts:rules.query.removeFilter')}
      </button>
    </div>
  );
}

/** What the catalog says about the chosen metric, as the hint of the name field. */
function MetricHint({
  name,
  metrics,
  loading,
  failed,
}: {
  readonly name: string;
  readonly metrics: readonly CatalogMetric[];
  readonly loading: boolean;
  readonly failed: boolean;
}) {
  const { t } = useTranslation(['common', 'alerts']);
  if (failed) {
    return <>{t('alerts:rules.query.catalogUnavailable')}</>;
  }
  if (!METRIC_NAME.test(name) || loading) {
    return <>{t('alerts:rules.query.nameHint')}</>;
  }
  const found = metrics.find((m) => m.name === name);
  if (found === undefined) {
    return (
      <span data-testid="alert-rule-query-unknown-metric">
        {t('alerts:rules.query.unknownMetric')}
      </span>
    );
  }
  return (
    <span data-testid="alert-rule-query-metric-info">
      {t('alerts:rules.query.metricInfo', {
        kind: found.kind,
        unit: found.unit ?? '—',
        count: found.seriesCount,
      })}
    </span>
  );
}

export function MetricQueryFields({ form, onChange, errors, diffDot }: MetricQueryFieldsProps) {
  const { t } = useTranslation(['common', 'alerts']);
  const labels = useRuleLabels();
  const id = useId();
  const name = form.queryName.trim();
  const prefix = useDebounced(name, SUGGEST_DEBOUNCE_MS);
  const names = useQuery({
    queryKey: alertMetricCatalogKeys.names(prefix),
    queryFn: ({ signal }) => listCatalogMetrics(prefix, signal),
    staleTime: 60_000,
    retry: false,
  });
  const validName = METRIC_NAME.test(name);
  const keys = useQuery({
    queryKey: alertMetricCatalogKeys.tagKeys(name),
    queryFn: ({ signal }) => listCatalogTagKeys(name, signal),
    enabled: validName,
    staleTime: 60_000,
    retry: false,
  });
  const keyNames = suggestionsOf(keys.data?.map((k) => k.key));
  const groupKeys = keyNames.filter((k) => !form.queryGroupBy.includes(k.value));
  const setFilter = (index: number, row: QueryFilterRow): void => {
    onChange({ queryFilters: form.queryFilters.map((r, i) => (i === index ? row : r)) });
  };
  return (
    <div className="alert-rule-grid alert-rule-query" data-testid="alert-rule-query">
      <QueryField
        field="query_name"
        label={t('alerts:rules.query.name')}
        htmlFor={`${id}-name`}
        errors={errors}
        dot={diffDot('query_name')}
        hint={
          <MetricHint
            name={name}
            metrics={names.data ?? []}
            loading={names.isPending || prefix !== name}
            failed={names.isError}
          />
        }
      >
        <SuggestInput
          id={`${id}-name`}
          value={form.queryName}
          onChange={(queryName) => {
            onChange({ queryName });
          }}
          suggestions={suggestionsOf(names.data?.map((m) => m.name))}
          maxLength={128}
          placeholder={t('alerts:rules.query.namePlaceholder')}
          data-testid="alert-rule-field-query_name"
        />
      </QueryField>
      <QueryField
        field="query_time_aggregation"
        label={t('alerts:rules.query.timeAggregation')}
        htmlFor={`${id}-time`}
        errors={errors}
        dot={diffDot('query_time_aggregation')}
        hint={t('alerts:rules.query.timeAggregationHint')}
      >
        <span className="alert-rule-native-select">
          <select
            id={`${id}-time`}
            className="alert-rule-input"
            value={form.queryTimeAggregation}
            data-testid="alert-rule-field-query_time_aggregation"
            onChange={(event) => {
              onChange({ queryTimeAggregation: event.target.value as TimeAggregation });
            }}
          >
            {TIME_AGGREGATIONS.map((agg) => (
              <option key={agg} value={agg}>
                {labels.timeAggregation(agg)}
              </option>
            ))}
          </select>
        </span>
      </QueryField>
      <QueryField
        field="query_space_aggregation"
        label={t('alerts:rules.query.spaceAggregation')}
        htmlFor={`${id}-space`}
        errors={errors}
        dot={diffDot('query_space_aggregation')}
        hint={t('alerts:rules.query.spaceAggregationHint')}
      >
        <span className="alert-rule-native-select">
          <select
            id={`${id}-space`}
            className="alert-rule-input"
            value={form.querySpaceAggregation}
            data-testid="alert-rule-field-query_space_aggregation"
            onChange={(event) => {
              onChange({ querySpaceAggregation: event.target.value as SpaceAggregation });
            }}
          >
            {SPACE_AGGREGATIONS.map((agg) => (
              <option key={agg} value={agg}>
                {labels.spaceAggregation(agg)}
              </option>
            ))}
          </select>
        </span>
      </QueryField>
      <QueryField
        field="query_filters"
        label={t('alerts:rules.query.filters')}
        errors={errors}
        dot={diffDot('query_filters')}
        hint={t('alerts:rules.query.filtersHint', { reserved: RESERVED_TAG_KEYS.join(', ') })}
        wide
      >
        <div className="alert-rule-rows" data-testid="alert-rule-field-query_filters">
          {form.queryFilters.map((row, index) => (
            <FilterRow
              // Rows have no id; the index is their identity while editing.
              key={index}
              index={index}
              row={row}
              metric={name}
              keys={keyNames}
              onChange={(next) => {
                setFilter(index, next);
              }}
              onRemove={() => {
                onChange({ queryFilters: form.queryFilters.filter((_, i) => i !== index) });
              }}
            />
          ))}
          <button
            type="button"
            className="control-button"
            data-testid="alert-rule-query-filter-add"
            disabled={form.queryFilters.length >= RULE_LIMITS.queryFilterKeys}
            onClick={() => {
              onChange({ queryFilters: [...form.queryFilters, { key: '', values: [] }] });
            }}
          >
            {t('alerts:rules.query.addFilter')}
          </button>
        </div>
      </QueryField>
      <QueryField
        field="query_group_by"
        label={t('alerts:rules.query.groupBy')}
        errors={errors}
        dot={diffDot('query_group_by')}
        hint={t('alerts:rules.query.groupByHint', { max: RULE_LIMITS.queryGroupBy })}
        wide
      >
        <TokenInput
          values={form.queryGroupBy}
          onChange={(queryGroupBy) => {
            onChange({ queryGroupBy });
          }}
          suggestions={groupKeys}
          max={RULE_LIMITS.queryGroupBy}
          maxLength={32}
          accept={(value) => TAG_KEY.test(value)}
          ariaLabel={t('alerts:rules.query.groupBy')}
          placeholder={t('alerts:rules.query.groupByPlaceholder')}
          data-testid="alert-rule-field-query_group_by"
        />
      </QueryField>
    </div>
  );
}
